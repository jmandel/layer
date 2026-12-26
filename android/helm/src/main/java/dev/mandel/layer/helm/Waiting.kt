package dev.mandel.layer.helm

import android.view.WindowManager
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.zIndex
import dev.mandel.layer.design.LayerIcons
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

// What the owner has said to a chat that's busy, until Helm reads it.

/** When a message will be read, beside it. */
internal val How.label get() = when (this) { How.AFTER -> "When done"; How.NEXT -> "Next step"; How.NOW -> "Now" }

/** Choosing that for one that's waiting. */
internal fun How.queueLabel(away: Boolean) = if (away && this == How.AFTER) "After you return the app" else label
private val How.choice get() = when (this) { How.AFTER -> "When it's done"; How.NEXT -> "At next step"; How.NOW -> "Interrupt now" }

/** Sending one so. */
internal val How.sending get() = when (this) { How.AFTER -> "Send when it's done"; How.NEXT -> "Send at next step"; How.NOW -> "Interrupt now" }

/** As in the menus, which open upwards from the thumb: what cuts work off is the furthest from it. */
internal val HOWS = listOf(How.NOW, How.NEXT, How.AFTER)

/** Default delivery mode for newly queued follow-up messages while Helm is busy. */
internal val DEFAULT_ENQUEUED_HOW = How.AFTER

/** A menu that leaves the keyboard up. Otherwise everything would drop from under the finger as it opened. */
internal val OVER_KEYBOARD = PopupProperties(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)

@Composable
internal fun HowItem(how: How, text: String, chosen: Boolean, onClick: () -> Unit) = DropdownMenuItem(
    text = {
        Column(Modifier.padding(vertical = 4.dp)) {
            Text(text)
            if (how == How.NOW) Text("Cuts off this step", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    },
    onClick = onClick,
    trailingIcon = if (chosen) ({ Icon(painterResource(LayerIcons.Check), "Chosen", Modifier.size(20.dp)) }) else null,
)

/** Has the message being changed wait again where it was: as it now is, or with [undone] as it had been. */
internal fun Agent.putBack(chatId: String, undone: Boolean) {
    val d = drafts[chatId]
    val e = d.editing ?: return
    val a = if (undone || d.text.isBlank() && d.files.isEmpty()) e.ask.also { drafts.cancel(chatId) }
    else e.ask.copy(text = d.text.trim(), files = d.files).also { drafts.take(chatId) }
    send(chatId, a.text, files = a.files, how = a.how, at = e.at)
}

/** Where a row that began at [from] is, after being dragged [by] pixels past rows [row] high. */
internal fun landing(from: Int, by: Float, row: Int, count: Int) = if (row <= 0) from else (from + (by / row).roundToInt()).coerceIn(0, count - 1)

/** About a third of [pane], up to three rows and a half. The half shows that there are more. */
internal fun waitingRoom(pane: Dp): Dp = (ROW * ((pane / 3 / ROW - 0.5f).roundToInt().coerceIn(1, 3) + 0.5f)).coerceAtMost(maxOf(ROW, pane / 2))

private val ROW = 48.dp
/** Narrower than this for its text size, and with room for it, a list has when each is read on a line of its own. */
private val TIGHT = 180.dp
private const val UNDO_MS = 6_000L

private data class Removed(val ask: Ask, val at: Int)

/**
 * Messages waiting in [chatId], in the owner's order. Drag to move one,
 * tap to change when it's read. Past [room] they scroll.
 */
@Composable
internal fun Waiting(chatId: String, asks: List<Ask>, room: Dp, gutter: Dp, away: Boolean, onEdit: (Ask) -> Boolean) {
    val agent = LocalContext.current.agent
    // As the owner just put them, until the agent has them so too.
    var shown by remember(asks) { mutableStateOf(asks) }
    var removed by remember { mutableStateOf<Removed?>(null) }
    var late by remember { mutableStateOf(false) }
    fun forget() { removed?.ask?.files?.forEach(agent::discard); removed = null }
    // If the chat has finished meanwhile, it's asked now, as it would have been.
    fun undo() { removed?.let { agent.send(chatId, it.ask.text, files = it.ask.files, how = it.ask.how, at = it.at) }; removed = null }
    LaunchedEffect(late) { if (late) { delay(UNDO_MS); late = false } }
    if (shown.isEmpty() && removed == null && !late) return

    val scroll = rememberScrollState()
    var dragged by remember { mutableStateOf<String?>(null) }
    var by by remember { mutableFloatStateOf(0f) }
    var row by remember { mutableIntStateOf(0) }
    val from = shown.indexOfFirst { it.id == dragged }
    val to = if (from < 0) -1 else landing(from, by, row, shown.size)
    fun move(id: String, at: Int) {
        val i = shown.indexOfFirst { it.id == id }
        if (i < 0 || at !in shown.indices || at == i) return
        forget()
        shown = shown.move(id, at)
        agent.moveAsk(chatId, id, at)
    }
    val density = LocalDensity.current
    val height = maxOf(room, with(density) { row.toDp() })
    if (from >= 0) FollowDrag(scroll, with(density) { height.roundToPx() }, row, { from * row + by }) { by += it }

    // One that's just been sent shows, even under a long list.
    var known by remember { mutableStateOf(asks.map { it.id }) }
    LaunchedEffect(asks) {
        val new = asks.indexOfLast { it.id !in known }
        known = asks.map { it.id }
        if (new >= 0) scroll.reveal(new, row)
    }
    val undoFor = LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(UNDO_MS, containsText = true, containsControls = true) ?: UNDO_MS
    LaunchedEffect(removed) { removed?.let { scroll.reveal(it.at, row); delay(undoFor); forget() } }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val tight = maxWidth / density.fontScale < TIGHT && room > ROW * 2
        Column {
            HorizontalDivider(Modifier.padding(horizontal = gutter), color = MaterialTheme.colorScheme.outlineVariant)
            Column(Modifier.heightIn(max = height).fadedEdges(scroll, MaterialTheme.colorScheme.surface).verticalScroll(scroll, enabled = from < 0)) {
                shown.forEachIndexed { i, a ->
                    if (removed?.at == i) RemovedRow(gutter, ::undo)
                    key(a.id) {
                        // The others make way for the one being moved.
                        val aside by animateIntAsState(
                            when { from < 0 || i == from -> 0; i in (from + 1)..to -> -row; i in to until from -> row; else -> 0 },
                            if (from < 0) snap() else spring(stiffness = 900f), label = "aside",
                        )
                        WaitingRow(
                            a, i, shown.size, gutter, tight || away, away,
                            Modifier.zIndex(if (i == from) 1f else 0f).offset { IntOffset(0, if (i == from) by.roundToInt() else aside) }.onSizeChanged { row = it.height },
                            lifted = i == from,
                            onGrab = { forget(); by = 0f; dragged = a.id },
                            onDrag = { by += it },
                            onDrop = { kept -> val at = to; dragged = null; if (kept) move(a.id, at) },
                            onMove = { move(a.id, it) },
                            onHow = { agent.hasten(chatId, a.id, it) },
                            onEdit = { if (!onEdit(a)) late = true },
                            onRemove = {
                                forget()
                                val taken = agent.removeAsk(chatId, a.id)
                                if (taken != null) removed = Removed(taken, i) else late = true
                            },
                        )
                    }
                }
                if ((removed?.at ?: -1) >= shown.size) RemovedRow(gutter, ::undo)
                if (late) Said("Helm has already read that one", gutter)
            }
        }
    }
}

/** Rows cut by an edge fade out there, so that they don't run into the words beyond it. */
private fun Modifier.fadedEdges(scroll: ScrollState, into: Color) = drawWithContent {
    drawContent()
    val h = 20.dp.toPx()
    if (scroll.canScrollBackward) drawRect(Brush.verticalGradient(listOf(into, into.copy(alpha = 0f)), 0f, h), size = Size(size.width, h))
    if (scroll.canScrollForward) drawRect(Brush.verticalGradient(listOf(into.copy(alpha = 0f), into), size.height - h, size.height), Offset(0f, size.height - h), Size(size.width, h))
}

/** Scrolls no further than it takes to show all of row [i]. */
private suspend fun ScrollState.reveal(i: Int, row: Int) {
    if (row <= 0) return
    withFrameNanos {} // a new row is there from the next frame
    val top = i * row
    if (top < value) animateScrollTo(top) else if (top + row > value + viewportSize) animateScrollTo(top + row - viewportSize)
}

/** Scrolls while a row is held at the edge of what shows. [top] is where that row is among them all. */
@Composable
private fun FollowDrag(scroll: ScrollState, room: Int, row: Int, top: () -> Float, onScrolled: (Float) -> Unit) {
    val at by rememberUpdatedState(top)
    val moved by rememberUpdatedState(onScrolled)
    LaunchedEffect(Unit) {
        while (true) {
            withFrameNanos {}
            val y = at() - scroll.value
            val step = when { y < 0 -> -row / 8f; y + row > room -> row / 8f; else -> 0f }
            if (step != 0f) moved(scroll.scrollBy(step))
        }
    }
}

@Composable
private fun WaitingRow(
    a: Ask, i: Int, count: Int, gutter: Dp, tight: Boolean, away: Boolean, modifier: Modifier, lifted: Boolean, onGrab: () -> Unit, onDrag: (Float) -> Unit, onDrop: (Boolean) -> Unit,
    onMove: (Int) -> Unit, onHow: (How) -> Unit, onEdit: () -> Unit, onRemove: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val grab by rememberUpdatedState(onGrab)
    val drag by rememberUpdatedState(onDrag)
    val drop by rememberUpdatedState(onDrop)
    Surface(modifier.fillMaxWidth(), color = if (lifted) scheme.surfaceContainerHighest else scheme.surface, contentColor = scheme.onSurface) {
        Row(
            Modifier.clickable(onClickLabel = "Change") { menu = true }.heightIn(min = ROW).semantics {
                customActions = listOfNotNull(
                    if (i > 0) CustomAccessibilityAction("Move up") { onMove(i - 1); true } else null,
                    if (i < count - 1) CustomAccessibilityAction("Move down") { onMove(i + 1); true } else null,
                    CustomAccessibilityAction("Edit") { onEdit(); true },
                    CustomAccessibilityAction("Remove") { onRemove(); true },
                )
            }.padding(start = if (count > 1) gutter - 14.dp else gutter, end = gutter),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (count > 1) Box(
                Modifier.size(ROW).pointerInput(Unit) {
                    detectVerticalDragGestures({ grab() }, { drop(true) }, { drop(false) }) { c, by -> c.consume(); drag(by) }
                },
                Alignment.Center,
            ) { Icon(painterResource(R.drawable.ic_helm_grip), null, Modifier.size(20.dp), tint = scheme.onSurfaceVariant) }
            val said = @Composable { m: Modifier ->
                Text(a.text.replace('\n', ' ').ifBlank { a.files.firstOrNull()?.name.orEmpty() }, m, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            val whenRead = @Composable {
                if (a.files.isNotEmpty()) {
                    Icon(painterResource(if (a.files.all { it.pictures > 0 }) LayerIcons.Image else R.drawable.ic_helm_file), "Files", Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
                    Text("${a.files.size}", Modifier.padding(start = 2.dp, end = 8.dp), style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
                }
                Text(a.how.queueLabel(away), style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant, maxLines = 1)
                Icon(painterResource(R.drawable.ic_helm_down), null, Modifier.padding(start = 4.dp).size(18.dp), tint = scheme.onSurfaceVariant)
                DropdownMenu(menu, { menu = false }, properties = OVER_KEYBOARD) {
                    for (h in HOWS) HowItem(h, h.choice, h == a.how) { menu = false; if (h != a.how) onHow(h) }
                    HorizontalDivider(color = scheme.outlineVariant)
                    DropdownMenuItem(text = { Text("Remove") }, onClick = { menu = false; onRemove() })
                    DropdownMenuItem(text = { Text("Edit") }, onClick = { menu = false; onEdit() })
                }
            }
            if (tight) Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                said(Modifier)
                Row(verticalAlignment = Alignment.CenterVertically) { whenRead() }
            } else {
                said(Modifier.weight(1f))
                Row(Modifier.padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) { whenRead() }
            }
        }
    }
}

@Composable
private fun Said(text: String, gutter: Dp, action: @Composable () -> Unit = {}) = Row(
    Modifier.fillMaxWidth().padding(horizontal = gutter).heightIn(min = ROW).semantics { liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically,
) {
    Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    action()
}

@Composable
private fun RemovedRow(gutter: Dp, onUndo: () -> Unit) = Said("Removed", gutter) { TextButton(onUndo, Modifier.heightIn(min = ROW)) { Text("Undo") } }

/** How a step the owner cut in on ended, from what the model was told of it. */
internal fun cutShort(told: String) = when {
    told.startsWith("Skipped") -> "Not started"
    told.startsWith("Stopped here") -> "Ended early for your message"
    else -> "You stopped this"
}
