package dev.mandel.layer.helm

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerMotion
import dev.mandel.layer.design.LocalLayerSignals
import dev.mandel.layer.design.SearchShape
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

// ---- models ----

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun ModelSheet(
    current: ModelChoice,
    title: String,
    onDismiss: () -> Unit,
    followDefaultLabel: String? = null,
    followingDefault: Boolean = false,
    onFollowDefault: (() -> Unit)? = null,
    onPick: (ModelChoice) -> Unit,
) {
    val agent = LocalContext.current.agent
    val models by agent.models.collectAsState()
    LaunchedEffect(Unit) { agent.refreshModels() }
    ModalBottomSheet(onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Text(title, Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
        LazyColumn(Modifier.navigationBarsPadding()) {
            if (followDefaultLabel != null && onFollowDefault != null) {
                item("follow-default") {
                    Row(
                        Modifier.fillMaxWidth().selectable(followingDefault) { onFollowDefault() }.heightIn(min = 56.dp).padding(horizontal = 24.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Same as default", style = MaterialTheme.typography.bodyLarge)
                            Text(followDefaultLabel, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (followingDefault) Icon(painterResource(LayerIcons.Check), "In use", Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            items(models.ifEmpty { if (followingDefault) emptyList() else listOf(current) }) { m ->
                val (name, from) = m.label.substringBefore(" · ").substringAfter(": ") to m.label.substringAfter(" · ", "")
                val selected = !followingDefault && m.modelId == current.modelId && m.accountId == current.accountId
                Row(
                    Modifier.fillMaxWidth().selectable(selected) { onPick(m) }.heightIn(min = 56.dp).padding(horizontal = 24.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(name, style = MaterialTheme.typography.bodyLarge)
                        val source = from.ifEmpty { if (m.onPhone) "On this phone" else if (m.modelId == null) "The default set in Layer" else "" }
                        if (source.isNotBlank()) Text(source, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (selected) Icon(painterResource(LayerIcons.Check), "In use", Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

// ---- the box ----

private val ContextUsage.title get() = if (routineContext) "Routine context" else "Context"
private val ContextUsage.percent get() = "${(maxOf(tokenRatio ?: 0f, wireRatio) * 100).roundToInt()}%"

/** How full the context is. What it opens is [ContextDetails], kept apart so it stays when this goes. */
@Composable
internal fun ContextRing(usage: ContextUsage?, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val arc = when (usage?.level) {
        ContextLevel.GETTING_FULL -> scheme.primary
        ContextLevel.TIGHT -> LocalLayerSignals.current.attention
        ContextLevel.FULL -> scheme.error
        else -> LocalLayerSignals.current.ink3
    }
    val label = when {
        usage == null -> "Measuring context"
        usage.fill == null -> "${usage.title}, limit unknown. Tap for details"
        else -> {
            val resource = if (usage.limiting == ContextConstraint.WIRE) "request size" else "tokens"
            "${usage.title} ${usage.percent} full, $resource. Tap for details"
        }
    }
    IconButton(onClick, Modifier.size(TouchMin).semantics { contentDescription = label }, enabled = usage != null) {
        Canvas(Modifier.size(16.dp)) {
            val width = when (usage?.level) {
                ContextLevel.FULL -> 3.dp.toPx()
                ContextLevel.TIGHT -> 2.5.dp.toPx()
                else -> 2.dp.toPx()
            }
            val radius = (size.minDimension - width) / 2
            drawCircle(scheme.surfaceContainerHighest, radius, style = Stroke(width))
            usage?.fill?.let {
                drawArc(arc, -90f, 360f * it, false, Offset(width / 2, width / 2),
                    Size(radius * 2, radius * 2), style = Stroke(width))
            }
        }
    }
}

@Composable
internal fun ContextDetails(usage: ContextUsage, chat: Chat, path: List<Entry>, onDismiss: () -> Unit, onView: (Int) -> Unit) {
    val index = usage.lastCompactionId?.let { id -> path.indexOfFirst { it.id == id } } ?: -1
    val lastSummary by produceState<CompactionSummary?>(null, path, index) {
        value = if (index < 0) null else withContext(Dispatchers.Default) { CompactionSummary.from(path[index], path, index) }
    }
    ContextSheet(usage, chat, lastSummary, onDismiss, if (index < 0) null else ({ onView(index) }))
}

/** "40K", "42.9M": as much of a count as anyone can use. */
internal fun compactCount(n: Long): String {
    fun scaled(unit: Double, name: String): String {
        val value = n / unit
        return (if (value < 10) String.format(Locale.US, "%.1f", value).removeSuffix(".0") else if (name == "K") value.roundToInt().toString()
            else String.format(Locale.US, "%.1f", value).removeSuffix(".0")) + name
    }
    return when {
        n < 1_000 -> n.toString()
        n < 999_500 -> scaled(1e3, "K")
        n < 999_950_000 -> scaled(1e6, "M")
        else -> scaled(1e9, "B")
    }
}

/** How full it is, and whether that's anything to think about. */
internal fun contextHeadline(usage: ContextUsage): String {
    if (usage.fill == null) return "Limit unknown"
    return "${usage.percent} used · " + when (usage.level) {
        ContextLevel.QUIET -> "plenty of room"
        ContextLevel.GETTING_FULL -> "getting full"
        ContextLevel.TIGHT -> "little room left"
        ContextLevel.FULL -> "full"
    }
}

internal fun requestSize(bytes: Int) = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${(bytes / 1024f).roundToInt()} KiB"
    bytes % (1024 * 1024) == 0 -> "${bytes / (1024 * 1024)} MiB"
    else -> String.format(Locale.US, "%.2f MiB", bytes / 1048576f)
}

@Composable
private fun ContextLine(name: String, value: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium.tabular)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ContextSheet(
    usage: ContextUsage,
    chat: Chat,
    lastCompaction: CompactionSummary?,
    onDismiss: () -> Unit,
    onView: (() -> Unit)?,
) {
    // Rounded until the owner asks for more.
    var exact by rememberSaveable { mutableStateOf(false) }
    fun count(n: Number) = if (exact) String.format(Locale.US, "%,d", n) else compactCount(n.toLong())
    val precise = Modifier.clip(TileShape).clickable(role = Role.Button, onClickLabel = if (exact) "Show rounded counts" else "Show exact counts") { exact = !exact }
    val scheme = MaterialTheme.colorScheme
    ModalBottomSheet(onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = scheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
            .padding(horizontal = 24.dp).padding(bottom = 24.dp), Arrangement.spacedBy(12.dp)) {
            Text(usage.title, style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
            Text(contextHeadline(usage), style = MaterialTheme.typography.titleLarge.tabular)
            val barRatio = usage.fill ?: usage.tokenRatio
            barRatio?.let { ratio ->
                val fill = ratio.coerceIn(0f, 1f)
                val barColor = if (usage.level == ContextLevel.FULL) scheme.error else scheme.primary
                val trackColor = scheme.surfaceContainerHighest
                Canvas(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape).background(trackColor)) {
                    val w = if (fill > 0f) maxOf(size.width * fill, 3.dp.toPx()).coerceAtMost(size.width) else 0f
                    if (w > 0f) {
                        drawRoundRect(barColor, topLeft = Offset.Zero, size = Size(w, size.height), cornerRadius = CornerRadius(size.height / 2f, size.height / 2f))
                    }
                }
            }
            Text(usage.tokenLimit?.let { "${count(usage.activeTokens)} of ${count(it)} tokens" } ?: "${count(usage.activeTokens)} tokens · limit unknown",
                precise.fillMaxWidth().heightIn(min = TouchMin).wrapContentHeight(), style = MaterialTheme.typography.bodyMedium.tabular, color = scheme.onSurfaceVariant)
            if (usage.routineContext || usage.wireRatio >= 0.5f || usage.limiting == ContextConstraint.WIRE) {
                val label = if (usage.limiting == ContextConstraint.WIRE) "Request size (limiting)" else "Request size"
                ContextLine(label, "${requestSize(usage.wireBytes)} / ${requestSize(usage.wireLimit)}")
            }
            Text(when {
                usage.routineContext -> "Helm can omit older runs to fit the routine budget."
                usage.smallContext -> "Long tool results are shortened to fit this model."
                else -> "Helm can shorten older context while keeping your chat intact."
            }, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            val changes = buildList {
                val t = usage.trimmedCount
                val c = usage.collapsedCount
                if (t > 0) add(if (t == 1) "1 tool result trimmed" else "$t tool results trimmed")
                if (c > 0) add(if (c == 1) "1 section summarized" else "$c sections summarized")
            }.joinToString(", ")
            val delta = lastCompaction?.deltaLabel()
            if (usage.lastCompactionId != null && (delta != null || changes.isNotEmpty() || onView != null)) {
                Row(
                    Modifier.fillMaxWidth()
                        .then(if (onView != null) Modifier.clickable(onClickLabel = "Jump to last compaction", onClick = onView) else Modifier)
                        .heightIn(min = 48.dp)
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Last compaction", style = MaterialTheme.typography.titleSmall)
                        if (delta != null) Text(delta, style = MaterialTheme.typography.bodyMedium.tabular)
                        if (changes.isNotEmpty()) Text(changes, style = MaterialTheme.typography.bodySmall.tabular, color = scheme.onSurfaceVariant)
                    }
                    if (onView != null) Chevron()
                }
            }
            HorizontalDivider(color = scheme.outlineVariant)
            ContextLine("Whole chat", "${count(chat.tokensIn)} in · ${count(chat.tokensOut)} out",
                precise.heightIn(min = TouchMin).wrapContentHeight())
            if (chat.spent > 0) ContextLine("Reported cost", String.format(Locale.US, "$%.2f", chat.spent / 1_000_000.0))
        }
    }
}

/** Whether the box shows all it has, or is the one row it is at rest. */
internal fun composerExpanded(focused: Boolean, draft: Draft, listening: Boolean) =
    focused || listening || draft.text.isNotEmpty() || draft.files.isNotEmpty() || draft.editing != null

/**
 * Whether the microphone fits a row [width] wide beside [others] buttons, and still leaves room for the words there.
 * It's the first to go, since the keyboard has one too.
 */
internal fun roomForMic(width: Dp, others: Int): Boolean = width >= 8.dp + TouchMin * (others + 1) + 72.dp

/** Whether the model selector fits beside [buttons] touch slots in a row [width] wide. */
internal fun roomForModel(width: Dp, buttons: Int): Boolean = width >= 8.dp + TouchMin * buttons + 72.dp

/**
 * What to do next, all within reach of a thumb. At rest it's one row. Once there's something to say, the message is
 * on top, and under it what goes with it (files, tools, the model) and ways to send it. What's in
 * it is the draft of [chat], or Home's. While the chat is busy ([onStop]) and
 * there's something to send, the Send button becomes a split pill whose chevron opens delivery timing.
 * Each new [focus] puts the cursor in it.
 */
@Composable
fun Composer(
    host: Host, chat: String?, hint: String, modifier: Modifier = Modifier,
    ownership: ScreenOwnership? = null, listenAtOnce: Boolean = false, onStop: (() -> Unit)? = null, model: String? = null, onModel: () -> Unit = {},
    off: Set<Tools.Group> = emptySet(), onAllow: ((Tools.Group, Boolean) -> Unit)? = null, focus: Int = 0,
    contextLevel: ContextLevel? = null, contextRing: (@Composable () -> Unit)? = null, onSend: (Draft, How) -> Unit,
) {
    val agent = LocalContext.current.agent
    val drafts = agent.drafts
    val draft = drafts[chat]
    var adding by remember { mutableStateOf(false) }
    var allowing by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val ready = draft.text.isNotBlank() || draft.files.isNotEmpty()
    /** Sent with nothing more said. */
    val usual = draft.editing?.ask?.how ?: DEFAULT_ENQUEUED_HOW
    val latestOnSend by rememberUpdatedState(onSend)
    fun send(how: How? = null) {
        host.voice.stop()
        if (drafts[chat].let { it.text.isBlank() && it.files.isEmpty() }) return
        val d = drafts.take(chat)
        latestOnSend(d, how ?: d.editing?.ask?.how ?: DEFAULT_ENQUEUED_HOW)
    }
    fun listen() {
        val before = drafts[chat].text.trimEnd()
        host.dictate { t, last -> drafts.write(chat, if (before.isEmpty()) t else "$before $t"); if (last && listenAtOnce) send() }
    }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var autoListened by rememberSaveable(chat) { mutableStateOf(false) }
    DisposableEffect(lifecycleOwner, listenAtOnce) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (listenAtOnce && !autoListened && event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                autoListened = true
                listen()
            }
        }
        if (listenAtOnce && !autoListened && lifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
            autoListened = true
            listen()
        } else if (listenAtOnce && !autoListened) {
            lifecycleOwner.lifecycle.addObserver(observer)
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            host.voice.stop()
        }
    }
    val cursor = remember { FocusRequester() }
    LaunchedEffect(focus) { if (focus > 0) cursor.requestFocus() }
    var focused by remember { mutableStateOf(false) }
    val expanded = composerExpanded(focused, draft, host.voice.listening)
    // Putting the keyboard away with nothing written is being done with it.
    val manager = LocalFocusManager.current
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    val idleText by rememberUpdatedState(draft.text.isEmpty())
    LaunchedEffect(focused, ime, density) {
        if (focused) snapshotFlow { ime.getBottom(density) > 0 }.dropWhile { !it }.filter { !it }.collect {
            if (idleText) manager.clearFocus()
        }
    }
    // What's put in from elsewhere leaves the cursor after it.
    var typed by rememberSaveable(chat, stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(draft.text, TextRange(draft.text.length))) }
    val value = if (typed.text == draft.text) typed else TextFieldValue(draft.text, TextRange(draft.text.length)).also { typed = it }

    val connected by Phone.server.collectAsState()
    val shell by LayerShell.state.collectAsState()
    val phoneBlocked = onAllow != null && Tools.Group.PHONE !in off && connected == null &&
        shell != LayerShell.State.UNKNOWN && shell != LayerShell.State.READY
    val toolsShown = expanded && onAllow != null
    val stoppable = onStop != null && ownership !is ScreenOwnership.RecoveryRequired
    val away = ownership is ScreenOwnership.Transfer
    val ring = contextRing?.takeIf { expanded || contextLevel != null && contextLevel >= ContextLevel.GETTING_FULL }
    val add: @Composable () -> Unit = { AddButton(phoneBlocked && !toolsShown) { adding = true } }
    val mic: @Composable () -> Unit = {
        LayerIconButton(
            R.drawable.ic_helm_mic, "Speak", onClick = { if (host.voice.listening) host.voice.stop() else listen() },
            tint = if (host.voice.listening) scheme.primary else scheme.onSurfaceVariant,
        )
    }
    Surface(modifier.fillMaxWidth(), shape = SearchShape, color = scheme.surfaceContainer, border = BorderStroke(1.dp, scheme.outlineVariant)) {
        Column(Modifier.animateContentSize(tween(LayerMotion.Standard))) {
            draft.editing?.let {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Editing", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = scheme.primary)
                    TextButton({
                        host.voice.stop()
                        // With nothing to wait for any more, it's the owner's to send or not.
                        if (chat != null) if (onStop != null) agent.putBack(chat, undone = true) else drafts.cancel(chat)?.let { e -> drafts.add(chat, e.ask.text, e.ask.files) }
                    }, Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                }
            }
            if (draft.files.isNotEmpty()) FileRow(draft.files, { drafts.remove(chat, it) }, null, Alignment.Start, Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp))
            // The field is the same one in both shapes, so it keeps its cursor and the keyboard as they change.
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp).padding(top = 4.dp, bottom = if (expanded) 0.dp else 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (!expanded) add()
                MessageField(
                    value, { v -> typed = v; if (v.text != draft.text) { host.voice.stop(); drafts.write(chat, v.text) } },
                    if (host.voice.listening) "Listening" else hint,
                    Modifier.weight(1f).padding(start = if (expanded) 12.dp else 4.dp, end = if (expanded) 12.dp else 0.dp)
                        .focusRequester(cursor).onFocusChanged { focused = it.isFocused },
                )
                if (!expanded) {
                    ring?.invoke()
                    mic()
                    if (stoppable) StopButton(requireNotNull(onStop))
                }
            }
            if (expanded) BoxWithConstraints {
                val splitSend = ready && onStop != null
                val others = 1 + listOf(toolsShown, ring != null, stoppable, ready).count { it } + if (splitSend) 1 else 0
                val showMic = host.voice.listening || !ready || roomForMic(this@BoxWithConstraints.maxWidth, others)
                val showModel = model != null && roomForModel(this@BoxWithConstraints.maxWidth, others + if (showMic) 1 else 0)
                Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    add()
                    // Coloured while something is off, or while Phone is on but Layer can't connect.
                    if (toolsShown) LayerIconButton(
                        R.drawable.ic_helm_tools,
                        when {
                            phoneBlocked -> "Tools, phone access unavailable"
                            off.isEmpty() -> "Tools"
                            else -> "Tools, ${off.size} off"
                        },
                        onClick = { allowing = true },
                        tint = when {
                            phoneBlocked -> LocalLayerSignals.current.attention
                            off.isNotEmpty() -> scheme.primary
                            else -> scheme.onSurfaceVariant
                        },
                    )
                    Box(Modifier.weight(1f)) { if (showModel) Named(shortModel(model), "Change model", onClick = onModel) }
                    ring?.invoke()
                    if (showMic) mic()
                    if (stoppable) StopButton(requireNotNull(onStop))
                    if (ready) SendButton(if (onStop != null) usual else null, away = away) { send(it) }
                }
            }
        }
    }
    if (allowing && onAllow != null) ToolSheet(off, { allowing = false }, { allowing = false; host.startControl() }, { allowing = false; host.allowLinux() }, onAllow)
    if (adding) AddSheet({ adding = false }, if (phoneBlocked) ({ adding = false; allowing = true }) else null) { adding = false; host.pick(chat, it) }
}

/** A model's name, without where it's from. */
internal fun shortModel(label: String) = label.substringBefore(" · ").substringAfter(": ")

@Composable
private fun MessageField(value: TextFieldValue, onValue: (TextFieldValue) -> Unit, hint: String, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge
    BasicTextField(
        value, onValue, modifier, textStyle = style.copy(color = scheme.onSurface), maxLines = 6,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        cursorBrush = SolidColor(scheme.primary),
    ) { field ->
        Box(Modifier.heightIn(min = TouchMin).padding(vertical = 10.dp), Alignment.CenterStart) {
            if (value.text.isEmpty()) Text(hint, style = style, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            field()
        }
    }
}

/**
 * The same box where only words go: a side chat, or a note to the agent on a call. While something is
 * under way ([onStop]) that can be stopped from here, and [enabled] says whether what's written may be sent.
 */
@Composable
internal fun CompactComposer(
    value: TextFieldValue, onValue: (TextFieldValue) -> Unit, hint: String, modifier: Modifier = Modifier,
    enabled: Boolean = true, field: Modifier = Modifier, onStop: (() -> Unit)? = null, onSend: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(modifier.fillMaxWidth(), shape = SearchShape, color = scheme.surfaceContainer, border = BorderStroke(1.dp, scheme.outlineVariant)) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.Bottom) {
            MessageField(value, onValue, hint, Modifier.weight(1f).then(field))
            if (onStop != null) StopButton(onStop)
            else if (value.text.isNotBlank()) SendButton(null, enabled) { onSend() }
        }
    }
}

/** With [warn], a dot says that something here needs the owner, though what it is isn't shown. */
@Composable
private fun AddButton(warn: Boolean, onClick: () -> Unit) = Box {
    LayerIconButton(LayerIcons.Add, if (warn) "Add photos or files. Phone access unavailable" else "Add photos or files", onClick)
    if (warn) AttentionDot(Modifier.align(Alignment.TopEnd).padding(top = 10.dp, end = 10.dp))
}

/** Not red: that's for what failed, and for hanging up. */
@Composable
private fun StopButton(onStop: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Box(Modifier.size(TouchMin).clip(CircleShape).clickable(role = Role.Button, onClick = onStop), Alignment.Center) {
        Box(Modifier.size(40.dp).background(scheme.onSurface, CircleShape), Alignment.Center) {
            Icon(painterResource(R.drawable.ic_helm_stop), "Stop this answer", Modifier.size(24.dp), tint = scheme.surface)
        }
    }
}

/** What's chosen now, in words, and a mark that says there's a choice. */
@Composable
private fun Named(text: String, description: String, lines: Int = 1, onClick: () -> Unit) = TextButton(onClick, Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 8.dp)) {
    Text(text, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge, maxLines = lines, overflow = TextOverflow.Ellipsis)
    Icon(painterResource(R.drawable.ic_helm_down), description, Modifier.padding(start = 4.dp).size(18.dp))
}

/** Sends as [usual], or opens delivery choices from the attached split chevron (or long-press). With no [usual] the chat is idle. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun SendButton(usual: How?, enabled: Boolean = true, away: Boolean = false, onSend: (How?) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    val feel = LocalHapticFeedback.current
    val scheme = MaterialTheme.colorScheme
    val fill = if (enabled) scheme.primary else scheme.surfaceContainerHigh
    val ink = if (enabled) scheme.onPrimary else LocalLayerSignals.current.ink3
    if (usual == null) {
        Box(
            Modifier.size(TouchMin).clip(CircleShape).clickable(enabled, role = Role.Button) { onSend(null) },
            Alignment.Center,
        ) {
            Box(Modifier.size(40.dp).background(fill, CircleShape), Alignment.Center) {
                Icon(painterResource(R.drawable.ic_helm_send), "Send", Modifier.size(24.dp), tint = ink)
            }
        }
        return
    }
    val leftShape = RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp, topEnd = 4.dp, bottomEnd = 4.dp)
    val rightShape = RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp, topEnd = 20.dp, bottomEnd = 20.dp)
    Box {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(TouchMin).clip(leftShape).combinedClickable(
                    enabled, role = Role.Button, onLongClickLabel = "Choose delivery time",
                    onLongClick = { feel.performHapticFeedback(HapticFeedbackType.LongPress); choosing = true },
                ) { onSend(null) }.semantics {
                    customActions = HOWS.filter { it != usual }.map { h -> CustomAccessibilityAction(h.sending(away)) { onSend(h); true } }
                },
                Alignment.Center,
            ) {
                Box(Modifier.padding(start = 4.dp, end = 1.dp, top = 4.dp, bottom = 4.dp).size(width = 43.dp, height = 40.dp).background(fill, leftShape), Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_helm_send), usual.sending(away), Modifier.size(22.dp), tint = ink)
                }
            }
            Box(
                Modifier.size(TouchMin).clip(rightShape).clickable(enabled, role = Role.Button) { choosing = true },
                Alignment.Center,
            ) {
                Box(Modifier.padding(start = 1.dp, end = 4.dp, top = 4.dp, bottom = 4.dp).size(width = 43.dp, height = 40.dp).background(fill, rightShape), Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_helm_down), "Send options", Modifier.size(20.dp), tint = ink)
                }
            }
        }
        SendMenu(choosing, usual, away, { choosing = false }, onSend)
    }
}

@Composable
private fun SendMenu(open: Boolean, usual: How, away: Boolean = false, onDismiss: () -> Unit, onSend: (How) -> Unit) = DropdownMenu(open, onDismiss, properties = OVER_KEYBOARD) {
    for (h in HOWS) HowItem(h, h.sending(away), h == usual) { onDismiss(); onSend(h) }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun AddSheet(onDismiss: () -> Unit, onTools: (() -> Unit)?, onPick: (Pick) -> Unit) = ModalBottomSheet(onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
    Column(Modifier.navigationBarsPadding().padding(start = 24.dp, end = 24.dp, bottom = 16.dp), Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            for ((what, icon, name) in listOf(
                Triple(Pick.CAMERA, R.drawable.ic_helm_camera, "Camera"), Triple(Pick.PHOTOS, LayerIcons.Image, "Photos"), Triple(Pick.FILES, R.drawable.ic_helm_file, "Files"),
            )) Surface({ onPick(what) }, Modifier.weight(1f), shape = TileShape, color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.padding(vertical = 16.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
                    Icon(painterResource(icon), null, Modifier.size(24.dp))
                    Text(name, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
            }
        }
        // What the dot on the button was about.
        if (onTools != null) Row(
            Modifier.fillMaxWidth().clip(TileShape).clickable(role = Role.Button, onClick = onTools).heightIn(min = TouchMin).padding(horizontal = 4.dp),
            Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
        ) {
            AttentionDot()
            Text("Helm can't reach the phone", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text("Tools", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
    }
}

/** What Helm may use in this chat. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun ToolSheet(
    off: Set<Tools.Group>, onDismiss: () -> Unit, onPhoneFix: () -> Unit, onLinux: () -> Unit,
    onAllow: (Tools.Group, Boolean) -> Unit,
) = androidx.compose.material3.ModalBottomSheet(onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
    Column(Modifier.navigationBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 8.dp)) {
        Text("Tools", Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
        val ctx = LocalContext.current
        val agent = ctx.agent
        val linux by agent.linux.state.collectAsState()
        val connected by Phone.server.collectAsState()
        val shell by LayerShell.state.collectAsState()
        LaunchedEffect(Unit) {
            agent.linux.refresh()
            if (connected == null) Phone.connect(ctx)
        }
        val phoneUnavailable = connected == null && shell != LayerShell.State.UNKNOWN && shell != LayerShell.State.READY
        for (g in Tools.Group.entries) if (g != Tools.Group.LINUX || linux != Linux.State.NONE) {
            ToolGroupRow(
                g = g,
                enabled = g !in off,
                linux = linux,
                phoneUnavailable = phoneUnavailable,
                shell = shell,
                horizontalPadding = 24.dp,
                onPhoneFix = onPhoneFix,
                onLinux = onLinux,
                onAllow = { on -> onAllow(g, on) },
            )
        }
    }
}

/** Shared tool toggle row for both composer ToolSheet and SettingsScreen. */
@Composable
internal fun ToolGroupRow(
    g: Tools.Group, enabled: Boolean, linux: Linux.State, phoneUnavailable: Boolean, shell: LayerShell.State,
    horizontalPadding: Dp, showAccessAction: Boolean = true, onPhoneFix: () -> Unit, onLinux: () -> Unit, onAllow: (Boolean) -> Unit,
) {
    val linuxBlocked = g == Tools.Group.LINUX && linux != Linux.State.READY
    val phoneBlocked = g == Tools.Group.PHONE && phoneUnavailable
    Row(
        Modifier.fillMaxWidth()
            .then(
                if (linuxBlocked) Modifier
                else Modifier.toggleable(enabled, role = Role.Switch, onValueChange = onAllow),
            ).heightIn(min = 64.dp).padding(horizontal = horizontalPadding, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(g.label, style = MaterialTheme.typography.bodyLarge)
                if (g.needsLayer) {
                    Icon(
                        painterResource(LayerIcons.LayerMark),
                        contentDescription = "Powered by Layer",
                        modifier = Modifier.size(14.dp),
                        tint = if (phoneBlocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                when {
                    g == Tools.Group.LINUX && linux == Linux.State.SETTING_UP -> "Setting up Linux…"
                    else -> g.about
                },
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (phoneBlocked) {
                Text(
                    when (shell) {
                        LayerShell.State.HELPER_STOPPED -> "Layer's phone bridge stopped after restart."
                        LayerShell.State.OLD_LAYER -> "Update Layer to connect."
                        else -> "Allow phone access in Layer to connect."
                    },
                    modifier = Modifier.padding(top = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                if (showAccessAction && shell != LayerShell.State.OLD_LAYER) InlineAction("Open Layer", onClick = onPhoneFix)
            }
        }
        if (g == Tools.Group.LINUX && linux == Linux.State.NOT_ALLOWED) {
            if (showAccessAction) FilledTonalButton(onLinux, Modifier.heightIn(min = 48.dp)) { Text("Open Layer") }
        } else if (!linuxBlocked) {
            androidx.compose.material3.Switch(enabled, null)
        }
    }
}

/** Files with a message: pictures as themselves, the rest by name. Once sent, there's nothing to remove and the pictures open. */
@Composable
internal fun FileRow(files: List<Attached>, onRemove: ((Attached) -> Unit)?, openFile: ((Attached, Viewing?) -> Unit)?, align: Alignment.Horizontal, modifier: Modifier = Modifier) {
    val agent = LocalContext.current.agent
    val shown = remember { mutableStateMapOf<String, ImageBitmap>() }
    val spots = remember { mutableMapOf<String, Rect>() }
    fun gallery(selected: Attached): Viewing? {
        if (selected.pictures == 0) return null
        val shots = files.filter { it.pictures > 0 }.flatMap { file ->
            val at = { spots[file.id] ?: Rect.Zero }
            val original = agent.chats.attachment(file.id)
            if (file.pages == 0) listOf(file to Shot(file.displayTitle, original, preview = shown[file.id], at = at))
            else List(file.pages) { p -> file to Shot("${file.displayTitle}, page ${p + 1}", original, p, shown[file.id].takeIf { p == 0 }, at) }
        }
        val first = shots.indexOfFirst { it.first == selected }
        return if (first >= 0) Viewing(shots.map { it.second }, first) else null
    }
    LazyRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, align)) {
        items(files, key = { it.id }) { a ->
            LaunchedEffect(a.id) {
                if (a.pictures > 0) withContext(Dispatchers.IO) { agent.chats.picture(a.picture(0), 256) }?.let { shown[a.id] = it }
            }
            val picture = shown[a.id]
            Box {
                Surface(Modifier.height(72.dp).then(if (openFile == null) Modifier else Modifier.clickable { openFile(a, gallery(a)) }), shape = TileShape, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                    if (picture != null) Image(
                        picture, a.name,
                        Modifier.size(72.dp).onGloballyPositioned { spots[a.id] = it.spot() },
                        contentScale = ContentScale.Crop,
                    )
                    else Row(Modifier.widthIn(max = 200.dp).padding(start = 12.dp, end = if (onRemove != null) 36.dp else 12.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                        Icon(painterResource(R.drawable.ic_helm_file), null, Modifier.size(24.dp))
                        Text(a.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                // The mark is small but its corner of the tile is a full touch target.
                if (onRemove != null) Box(Modifier.align(Alignment.TopEnd).size(48.dp).clickable { onRemove(a) }.padding(4.dp), Alignment.TopEnd) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.inverseSurface) {
                        Icon(painterResource(LayerIcons.Close), "Remove ${a.name}", Modifier.padding(4.dp).size(14.dp), tint = MaterialTheme.colorScheme.inverseOnSurface)
                    }
                }
            }
        }
    }
}
