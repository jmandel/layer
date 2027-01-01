package dev.mandel.layer.helm

import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerMotion
import dev.mandel.layer.design.PillSearch
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.TouchMin
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

// ---- the one row on top ----

private val HEADER = 52.dp
private val TAB_PAD = 12.dp

/** Below this a rail names only the tab it's on. */
private val TABS_MIN = 300.dp

internal enum class HeaderTabs { Row, Menu }

/** How the tabs, [widths] wide, fit a header of [width] with [room] free beside the trailing actions. */
internal fun headerTabs(width: Float, widths: List<Float>, room: Float): HeaderTabs =
    if (width >= TABS_MIN.value && widths.sum() <= room) HeaderTabs.Row else HeaderTabs.Menu

internal fun cutoutTopPadding(cutout: CutoutLayout): Dp = when (cutout) {
    is CutoutLayout.Center -> cutout.heightDp.dp
    is CutoutLayout.Leading -> cutout.heightDp.dp
    is CutoutLayout.Trailing -> cutout.heightDp.dp
    CutoutLayout.None -> 0.dp
}

/** Home's tabs, Search and Settings in one even row, placed cleanly below any overlapping camera cutout. */
@Composable
internal fun HomeHeader(
    tab: HomeTab, onTab: (HomeTab) -> Unit, counts: Map<HomeTab, Int>, gutter: Dp,
    onSearch: () -> Unit, onSettings: () -> Unit,
) {
    val (measure, cutout) = rememberBarCutout()
    val style = MaterialTheme.typography.labelLarge.tabular
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    fun label(t: HomeTab) = t.title + (counts[t]?.takeIf { it > 0 }?.let { " ·$it" } ?: "")
    BoxWithConstraints(measure.fillMaxWidth().padding(top = cutoutTopPadding(cutout))) {
        val widths = HomeTab.entries.map { t ->
            with(density) { measurer.measure(label(t), style, maxLines = 1).size.width.toDp() }.value + 2 * TAB_PAD.value
        }
        // The words sit on the rail, and so do the trailing icons in their larger targets.
        val edge = (gutter - TAB_PAD).coerceAtLeast(0.dp)
        val trailingWidth = TouchMin * 2
        val room = (maxWidth - edge - edge - trailingWidth).value
        val shape = headerTabs(maxWidth.value, widths, room)
        Row(
            Modifier.fillMaxWidth().heightIn(min = HEADER).padding(start = edge, end = edge),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                when (shape) {
                    HeaderTabs.Menu -> TabMenu(tab, onTab) { label(it) }
                    HeaderTabs.Row -> Tabs(HomeTab.entries, tab, onTab) { label(it) }
                }
            }
            LayerIconButton(LayerIcons.Search, tab.searchHint, onClick = onSearch)
            LayerIconButton(LayerIcons.Settings, "Settings", onClick = onSettings)
        }
    }
}

@Composable
private fun Tabs(tabs: List<HomeTab>, selected: HomeTab, onTab: (HomeTab) -> Unit, label: (HomeTab) -> String) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.selectableGroup()) {
        for (t in tabs) {
            val on = t == selected
            Box(
                Modifier.heightIn(min = TouchMin).widthIn(min = TouchMin).clip(PillShape)
                    .selectable(on, role = Role.Tab, onClick = { onTab(t) }),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.heightIn(min = 36.dp).clip(PillShape)
                        .background(if (on) scheme.surfaceContainerHigh else Color.Transparent)
                        .padding(horizontal = TAB_PAD, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label(t), style = MaterialTheme.typography.labelLarge.tabular,
                        color = if (on) scheme.onSurface else scheme.onSurfaceVariant, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun TabMenu(selected: HomeTab, onTab: (HomeTab) -> Unit, label: (HomeTab) -> String) {
    var open by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    Box {
        Row(
            Modifier.heightIn(min = TouchMin).clip(PillShape)
                .clickable(role = Role.DropdownList, onClickLabel = "Choose a list") { open = true }
                .padding(horizontal = TAB_PAD),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(label(selected), Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge.tabular,
                color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(painterResource(R.drawable.ic_helm_down), null, Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
        }
        DropdownMenu(open, { open = false }) {
            for (t in HomeTab.entries) DropdownMenuItem({ Text(label(t)) }, { open = false; onTab(t) })
        }
    }
}

// ---- what's within reach of a thumb ----

@Composable
internal fun DockButton(@DrawableRes icon: Int, description: String, modifier: Modifier = Modifier, onClick: () -> Unit) = Surface(
    onClick, modifier.size(TouchMin), shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainer,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
) {
    Box(contentAlignment = Alignment.Center) {
        Icon(painterResource(icon), description, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun DockPill(@DrawableRes icon: Int, label: String, onClick: () -> Unit) = Surface(
    onClick, Modifier.heightIn(min = TouchMin), shape = PillShape, color = MaterialTheme.colorScheme.surfaceContainer,
    contentColor = MaterialTheme.colorScheme.onSurface, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
) {
    Row(Modifier.padding(start = 14.dp, end = 18.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Icon(painterResource(icon), null, Modifier.size(20.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** What isn't used often on a tab, beside its Search. */
@Composable
internal fun DockMenu(description: String, actions: List<MenuAction>) {
    var open by remember { mutableStateOf(false) }
    Box {
        DockButton(LayerIcons.More, description) { open = true }
        DropdownMenu(open, { open = false }) {
            actions.forEach { (label, action) -> DropdownMenuItem({ Text(label) }, { open = false; action() }) }
        }
    }
}

/** Search in the dock's place. [begin] puts the cursor in it once, not when it's only come back to. */
@Composable
internal fun DockSearch(query: String, onQuery: (String) -> Unit, hint: String, begin: Boolean, onBegun: () -> Unit, close: () -> Unit) {
    val cursor = remember { FocusRequester() }
    PillSearch(query, onQuery, hint, Modifier.focusRequester(cursor)) {
        LayerIconButton(LayerIcons.Close, "Close search", close)
    }
    LaunchedEffect(begin) {
        if (begin) {
            cursor.requestFocus()
            onBegun()
        }
    }
}

// ---- a chat in the list ----

private val SWIPE_BUTTON = 52.dp
private val SWIPE_GAP = 6.dp
private val SWIPE_TRAY_GAP = 6.dp
private val SWIPE_REVEAL = SWIPE_BUTTON * 2 + SWIPE_GAP + SWIPE_TRAY_GAP
private val SWIPE_ACTION_SHAPE = RoundedCornerShape(14.dp)

internal enum class SwipeOutcome { Closed, Revealed, FullArchive }

internal enum class SwipeIntent { Undecided, Swipe, Yield }

/** How much further across than along a finger has to go before a row takes it: within about 30° of level. */
private const val SWIPE_DOMINANCE = 1.75f

/**
 * Whether a finger that's gone [dx] toward the end and [dy] down wants the row or the list. Only [open] rows can go
 * toward the end, so a closed one leaves that to the list too. Once yielded, a gesture is never asked about again.
 */
internal fun classifySwipeIntent(dx: Float, dy: Float, touchSlop: Float, open: Boolean): SwipeIntent = when {
    abs(dx) < touchSlop && abs(dy) < touchSlop -> SwipeIntent.Undecided
    abs(dx) <= SWIPE_DOMINANCE * abs(dy) -> SwipeIntent.Yield
    dx > 0f && !open -> SwipeIntent.Yield
    else -> SwipeIntent.Swipe
}

/** A finger that's still for this long before it lifts has no speed left. */
private const val SWIPE_REST_MS = 40L

/** What [id] does next. Null once it lifts, or someone else has the gesture. */
private suspend fun AwaitPointerEventScope.nextMove(id: PointerId): PointerInputChange? =
    awaitPointerEvent().changes.firstOrNull { it.id == id }?.takeIf { it.pressed && !it.isConsumed }

/** Sideways swipes, with everything else left to the list. Distances and speeds are toward the end. */
private suspend fun PointerInputScope.detectRowSwipes(
    rtl: Boolean, open: () -> Boolean, onStart: () -> Unit, onDrag: (Float) -> Unit, onStop: (velocity: Float) -> Unit,
) = awaitEachGesture {
    val down = awaitFirstDown(requireUnconsumed = false)
    // The row moves under the finger, so speed is told from how far the finger went and not from where it is in the row.
    val tracker = VelocityTracker().apply { addPosition(down.uptimeMillis, Offset.Zero) }
    var gone = Offset.Zero
    var movedAt = down.uptimeMillis
    fun follow(change: PointerInputChange) {
        val step = change.positionChange()
        if (step == Offset.Zero) return
        gone += if (rtl) Offset(-step.x, step.y) else step
        movedAt = change.uptimeMillis
        tracker.addPosition(movedAt, gone)
    }
    val slop = viewConfiguration.touchSlop
    var change = down
    var intent = SwipeIntent.Undecided
    while (intent == SwipeIntent.Undecided) {
        change = nextMove(down.id) ?: return@awaitEachGesture
        follow(change)
        intent = classifySwipeIntent(gone.x, gone.y, slop, open())
    }
    if (intent == SwipeIntent.Yield) return@awaitEachGesture
    var velocity = 0f
    onStart()
    try {
        var at = gone.x.sign * slop // It starts from under the finger, not a slop behind.
        while (true) {
            change.consume()
            onDrag(gone.x - at)
            at = gone.x
            change = nextMove(down.id) ?: break
            follow(change)
        }
        val lifted = currentEvent.changes.firstOrNull { it.id == down.id }
        if (lifted != null && !lifted.isConsumed && lifted.uptimeMillis - movedAt <= SWIPE_REST_MS) {
            val most = viewConfiguration.maximumFlingVelocity
            velocity = tracker.calculateVelocity(Velocity(most, most)).x
        }
    } finally { onStop(velocity) }
}

/** Drag distance at which Archive takes over the full revealed tray as the default action. */
internal fun fullSwipeThresholdPx(rowWidthPx: Float, revealPx: Float): Float {
    if (rowWidthPx <= 0f) return revealPx * 1.55f
    return maxOf(revealPx * 1.55f, rowWidthPx * 0.45f).coerceAtMost(rowWidthPx * 0.65f)
}

/** Hysteresis around [fullThresholdPx] so a hovering thumb doesn't flicker the armed state or double-tick haptics. */
internal fun isFullSwipeArmed(dragPx: Float, armed: Boolean, fullThresholdPx: Float): Boolean =
    if (armed) dragPx >= fullThresholdPx * 0.92f else dragPx >= fullThresholdPx

/** Where a dragged chat row settles once the finger lifts. [dragPx] and [velocityPxPerSec] are positive toward start. */
internal fun settleChatSwipe(
    dragPx: Float,
    velocityPxPerSec: Float,
    revealPx: Float,
    fullThresholdPx: Float,
    flingPxPerSec: Float,
    wasRevealed: Boolean,
    armed: Boolean,
): SwipeOutcome {
    // Throwing it back is a change of mind, however far it had got.
    if (velocityPxPerSec <= -flingPxPerSec * 0.5f) return SwipeOutcome.Closed
    if (armed || dragPx >= fullThresholdPx || (velocityPxPerSec >= flingPxPerSec && dragPx >= revealPx * 1.25f)) {
        return SwipeOutcome.FullArchive
    }
    if (velocityPxPerSec >= flingPxPerSec * 0.5f && dragPx > 0f) return SwipeOutcome.Revealed
    val openCut = if (wasRevealed) revealPx * 0.72f else revealPx * 0.42f
    return if (dragPx >= openCut) SwipeOutcome.Revealed else SwipeOutcome.Closed
}

/**
 * How far a row let go at [dragPx] may swing on its way to the open tray. Always short of arming Archive, so catching
 * it on the way can't archive anything the finger didn't go for.
 */
internal fun revealLimitPx(dragPx: Float, revealPx: Float, fullThresholdPx: Float): Float =
    maxOf(dragPx, (revealPx + fullThresholdPx) / 2)

/** Holding it opens what can be done to the chat; dragging end-to-start reveals Edit and Archive, or arms Archive on full drag. */
@Composable
internal fun ChatRow(
    agent: Agent, head: Head, status: ChatPresence, time: String, selected: Boolean, gutter: Dp,
    revealed: Boolean, onRevealedChange: (Boolean) -> Unit,
    onClick: () -> Unit, onArchive: (() -> Unit)?, archiveStopsWork: Boolean = false,
    timeDescription: String? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val options = remember(head.id) { ChatOptionsState() }
    var confirmArchive by remember(head.id) { mutableStateOf(false) }
    val actions = remember(options, head) {
        options.options(context, scope, head).map { CustomAccessibilityAction(it.label) { it.run(); true } }
    }
    Box {
        SwipeChatRow(
            enabled = onArchive != null,
            revealed = revealed,
            settled = head.archivedAt,
            gutter = gutter,
            onRevealedChange = onRevealedChange,
            onEdit = { options.rename() },
            onRequestArchive = { confirmArchive = true },
        ) {
            HelmRow(
                head.title, status.summary, status.presence, time, selected,
                onClick = { if (revealed) onRevealedChange(false) else onClick() },
                onLongClick = { if (revealed) onRevealedChange(false); options.menu = true },
                gutter = gutter, customActions = actions, timeDescription = timeDescription,
            )
        }
        ChatOptions(options, agent, head)
        if (confirmArchive && onArchive != null) {
            AlertDialog(
                onDismissRequest = { confirmArchive = false },
                title = { Text("Archive chat?") },
                text = {
                    Text(
                        if (archiveStopsWork) "Archive “${head.title}”? Active work or open resources on this chat will stop."
                        else "Archive “${head.title}”? You can restore it later from Archived.",
                    )
                },
                confirmButton = {
                    TextButton({ confirmArchive = false; onArchive() }) {
                        Text("Archive", color = if (archiveStopsWork) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                    }
                },
                dismissButton = { TextButton({ confirmArchive = false }) { Text("Cancel") } },
            )
        }
    }
}

/**
 * Two-stage swipe tray: a short end-to-start drag settles open showing both Edit and Archive, while pulling past the
 * full-drag threshold expands Archive across the tray as the default action (firing [onRequestArchive] on release).
 */
@Composable
private fun SwipeChatRow(
    enabled: Boolean,
    revealed: Boolean,
    settled: Any?,
    gutter: Dp,
    onRevealedChange: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onRequestArchive: () -> Unit,
    content: @Composable () -> Unit,
) {
    val travel = remember { DragTravel() } // 0 or less, toward the start
    var dragging by remember { mutableStateOf(false) }
    var armed by remember { mutableStateOf(false) }
    var startedRevealed by remember { mutableStateOf(false) }
    LaunchedEffect(settled) {
        armed = false
        dragging = false
        travel.move(0f)
    }
    if (!enabled) return content()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val view = LocalView.current
    val layoutDirection = LocalLayoutDirection.current
    val latestEdit by rememberUpdatedState(onEdit)
    val latestArchive by rememberUpdatedState(onRequestArchive)
    val latestRevealChange by rememberUpdatedState(onRevealedChange)
    var width by remember { mutableIntStateOf(0) }
    val revealPx = with(density) { SWIPE_REVEAL.toPx() }
    val fullThresholdPx = fullSwipeThresholdPx(width.toFloat(), revealPx)
    val flingPx = with(density) { LayerMotion.Fling.toPx() }
    val inset = (gutter - 8.dp).coerceAtLeast(0.dp)
    val insetPx = with(density) { inset.toPx() }
    fun settle(to: Float, velocity: Float = 0f, limit: Float = width.toFloat()) =
        travel.settle(scope, to, velocity, within = -limit..0f)

    LaunchedEffect(revealed) {
        // Closing it by hand already has it on its way, at the finger's speed.
        if (!revealed && !dragging && travel.target != 0f) {
            armed = false
            settle(0f)
        }
    }

    val moved by remember { derivedStateOf { travel.at < -0.5f } }
    val armedFraction = animateFloatAsState(if (armed) 1f else 0f, LayerMotion.settle(), label = "swipe-archive-armed")
    val unarmed by remember { derivedStateOf { armedFraction.value < 0.99f } }
    val scheme = MaterialTheme.colorScheme
    val archiveBg by animateColorAsState(if (armed) scheme.error else scheme.errorContainer, LayerMotion.settle(), label = "swipe-archive-bg")
    val archiveFg by animateColorAsState(if (armed) scheme.onError else scheme.onErrorContainer, LayerMotion.settle(), label = "swipe-archive-fg")

    fun closeAnd(action: () -> Unit) {
        armed = false
        latestRevealChange(false)
        action()
        settle(0f)
    }

    fun start() {
        dragging = true
        travel.stop()
        startedRevealed = revealed
        latestRevealChange(true)
    }
    fun drag(delta: Float) {
        val next = (travel.at + delta).coerceIn(-width.toFloat(), 0f)
        val nextArmed = isFullSwipeArmed(-next, armed, fullThresholdPx)
        if (nextArmed != armed) {
            armed = nextArmed
            if (nextArmed) {
                val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
                else HapticFeedbackConstants.LONG_PRESS
                view.performHapticFeedback(constant)
            }
        }
        travel.move(next)
    }
    fun stop(velocity: Float) {
        dragging = false
        val outcome = settleChatSwipe(
            dragPx = -travel.at,
            velocityPxPerSec = -velocity,
            revealPx = revealPx,
            fullThresholdPx = fullThresholdPx,
            flingPxPerSec = flingPx,
            wasRevealed = startedRevealed,
            armed = armed,
        )
        armed = false
        when (outcome) {
            SwipeOutcome.FullArchive -> {
                latestRevealChange(false)
                latestArchive()
                settle(0f, velocity)
            }
            SwipeOutcome.Revealed -> {
                latestRevealChange(true)
                settle(-revealPx, velocity, revealLimitPx(-travel.at, revealPx, fullThresholdPx))
            }
            SwipeOutcome.Closed -> {
                latestRevealChange(false)
                settle(0f, velocity)
            }
        }
    }
    val latestRevealed by rememberUpdatedState(revealed)
    val latestStart by rememberUpdatedState({ start() })
    val latestDrag by rememberUpdatedState({ delta: Float -> drag(delta) })
    val latestStop by rememberUpdatedState({ velocity: Float -> stop(velocity) })

    Box(Modifier.fillMaxWidth().onSizeChanged { width = it.width }) {
        if (moved) {
            // Read only while measuring and placing, so following the finger composes nothing.
            val buttonPx = with(density) { SWIPE_BUTTON.toPx() }
            val gapPx = with(density) { SWIPE_GAP.toPx() }
            val trayGapPx = with(density) { SWIPE_TRAY_GAP.toPx() }
            fun exposedPx() = (-travel.at - trayGapPx).coerceIn(0f, (width - insetPx * 2f).coerceAtLeast(0f))
            fun besideEditPx() = maxOf(buttonPx, exposedPx() - buttonPx - gapPx)
            fun archivePx() = besideEditPx().let { it + (maxOf(buttonPx, exposedPx()) - it) * armedFraction.value }
            val named by remember(density, insetPx) { derivedStateOf { archivePx() >= with(density) { 120.dp.toPx() } } }
            Box(
                Modifier.matchParentSize().padding(horizontal = inset, vertical = 2.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                if (unarmed) {
                    Box(
                        Modifier
                            .offset { IntOffset(-(besideEditPx() + gapPx).roundToInt(), 0) }
                            .width(SWIPE_BUTTON)
                            .fillMaxHeight()
                            .graphicsLayer { alpha = 1f - armedFraction.value }
                            .clip(SWIPE_ACTION_SHAPE)
                            .background(scheme.surfaceContainerHigh)
                            .clickable(enabled = !armed && !dragging, role = Role.Button, onClickLabel = "Rename chat") {
                                closeAnd { latestEdit() }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(painterResource(LayerIcons.Edit), "Rename chat", Modifier.size(20.dp), tint = scheme.onSurface)
                    }
                }
                Box(
                    Modifier
                        .layout { measurable, constraints ->
                            val tray = measurable.measure(Constraints.fixed(
                                archivePx().roundToInt().coerceAtMost(constraints.maxWidth), constraints.maxHeight))
                            layout(tray.width, tray.height) { tray.place(0, 0) }
                        }
                        .clip(SWIPE_ACTION_SHAPE)
                        .background(archiveBg)
                        .clickable(enabled = !dragging, role = Role.Button, onClickLabel = "Archive chat") {
                            closeAnd { latestArchive() }
                        }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(painterResource(LayerIcons.Archive), "Archive chat", Modifier.size(20.dp), tint = archiveFg)
                        if (armed && named) {
                            Text("Archive", style = MaterialTheme.typography.labelLarge, color = archiveFg, maxLines = 1)
                        }
                    }
                }
            }
        }
        val surface = scheme.surface
        Box(
            Modifier
                .offset { IntOffset(travel.at.roundToInt(), 0) }
                .drawBehind {
                    if (moved) {
                        val left = if (layoutDirection == LayoutDirection.Rtl) insetPx else 0f
                        drawRect(surface, topLeft = Offset(left, 0f), size = Size((size.width - insetPx).coerceAtLeast(0f), size.height))
                    }
                }
                .pointerInput(layoutDirection) {
                    // One still on its way shut can be caught and thrown either way.
                    detectRowSwipes(layoutDirection == LayoutDirection.Rtl, { latestRevealed || moved },
                        { latestStart() }, { latestDrag(it) }, { latestStop(it) })
                },
        ) { content() }
    }
}

/** Narrows a search. Tapping the one that's on turns it off. */
@Composable
internal fun ChatFilterBar(
    selected: ChatFilter?, counts: Map<ChatFilter, Int>, onSelect: (ChatFilter?) -> Unit, modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        for (filter in ChatFilter.entries) {
            val on = filter == selected
            val count = counts[filter] ?: 0
            Box(
                Modifier.heightIn(min = TouchMin).clip(PillShape)
                    .selectable(on, role = Role.Checkbox) { onSelect(if (on) null else filter) }
                    .semantics { contentDescription = "Only ${filter.label.lowercase()}, $count" }
                    .padding(end = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Surface(shape = PillShape, color = if (on) scheme.surfaceContainerHigh else scheme.surface,
                    border = BorderStroke(1.dp, if (on) scheme.outline else scheme.outlineVariant)) {
                    Text(if (count > 0) "${filter.label} $count" else filter.label,
                        Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.labelMedium.tabular,
                        color = if (on) scheme.onSurface else scheme.onSurfaceVariant, maxLines = 1)
                }
            }
        }
    }
}
