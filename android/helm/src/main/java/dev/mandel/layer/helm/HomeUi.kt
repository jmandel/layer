package dev.mandel.layer.helm

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.PillSearch
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.TouchMin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

// ---- the one row on top ----

private val HEADER = 52.dp
private val TAB_PAD = 12.dp

/** Below this a rail names only the tab it's on. */
private val TABS_MIN = 300.dp

internal enum class HeaderTabs { Row, AroundCamera, Menu }

/** How the tabs, [widths] wide, fit a header of [width] with [room] free at its start, and with a camera in its middle [beyond] it. */
internal fun headerTabs(width: Float, widths: List<Float>, room: Float, beyond: Float?): HeaderTabs = when {
    width < TABS_MIN.value -> HeaderTabs.Menu
    beyond == null -> if (widths.sum() <= room) HeaderTabs.Row else HeaderTabs.Menu
    widths.dropLast(1).sum() <= room && widths.last() <= beyond -> HeaderTabs.AroundCamera
    else -> HeaderTabs.Menu
}

/** Home's tabs and Settings, going round the camera where the pane has one. [counts] stand beside a tab when above zero. */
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
    BoxWithConstraints(measure.fillMaxWidth()) {
        val widths = HomeTab.entries.map { t ->
            with(density) { measurer.measure(label(t), style, maxLines = 1).size.width.toDp() }.value + 2 * TAB_PAD.value
        }
        val center = cutout as? CutoutLayout.Center
        // The words sit on the rail, and so do the trailing icons in their larger targets.
        val edge = (gutter - TAB_PAD).coerceAtLeast(0.dp)
        val start = edge + ((cutout as? CutoutLayout.Leading)?.insetDp ?: 0f).dp
        val end = edge + ((cutout as? CutoutLayout.Trailing)?.insetDp ?: 0f).dp
        val trailingWidth = TouchMin * 2
        val room = if (center != null) center.leftWidthDp - start.value - 4f
            else (maxWidth - start - end - trailingWidth).value
        val shape = headerTabs(maxWidth.value, widths, room, center?.let { it.rightWidthDp - 4f - (end + trailingWidth).value })
        val height = when (cutout) {
            is CutoutLayout.Center -> cutout.heightDp
            is CutoutLayout.Leading -> cutout.heightDp
            is CutoutLayout.Trailing -> cutout.heightDp
            CutoutLayout.None -> 0f
        }.dp
        Row(
            Modifier.fillMaxWidth().heightIn(min = maxOf(HEADER, height)).padding(start = start, end = end),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                if (center != null) Modifier.width(room.coerceAtLeast(0f).dp) else Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when (shape) {
                    HeaderTabs.Menu -> TabMenu(tab, onTab, ::label)
                    HeaderTabs.Row -> Tabs(HomeTab.entries, tab, onTab, ::label)
                    HeaderTabs.AroundCamera -> Tabs(HomeTab.entries.dropLast(1), tab, onTab, ::label)
                }
            }
            if (center != null) {
                Spacer(Modifier.width((center.gapDp + 8f).dp))
                if (shape == HeaderTabs.AroundCamera) Tabs(HomeTab.entries.takeLast(1), tab, onTab, ::label)
                Spacer(Modifier.weight(1f))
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

/** Holding it opens what can be done to the chat, and [onArchive] is also at the end of a swipe where there's one. */
@Composable
internal fun ChatRow(
    agent: Agent, head: Head, status: ChatPresence, time: String, selected: Boolean, gutter: Dp,
    onClick: () -> Unit, onArchive: (() -> Unit)?,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val options = remember(head.id) { ChatOptionsState() }
    val actions = remember(options, head) {
        options.options(context, scope, head).map { CustomAccessibilityAction(it.label) { it.run(); true } }
    }
    Box {
        SwipeAway(onArchive, head.archivedAt, gutter) {
            HelmRow(head.title, status.summary, status.presence, time, selected, onClick,
                onLongClick = { options.menu = true }, gutter = gutter, customActions = actions)
        }
        ChatOptions(options, agent, head)
    }
}

/** Does [away] once its content has been dragged far enough towards the start. A change of [settled] puts it back. */
@Composable
private fun SwipeAway(away: (() -> Unit)?, settled: Any?, gutter: Dp, content: @Composable () -> Unit) {
    val offset = remember { Animatable(0f) }
    LaunchedEffect(settled) { offset.snapTo(0f) }
    if (away == null) return content()
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(away)
    var width by remember { mutableStateOf(0) }
    val moved by remember { derivedStateOf { offset.value != 0f } }
    val fling = with(LocalDensity.current) { 800.dp.toPx() }
    val drag = rememberDraggableState { delta ->
        scope.launch { offset.snapTo((offset.value + delta).coerceIn(-width.toFloat(), 0f)) }
    }
    val scheme = MaterialTheme.colorScheme
    Box(Modifier.onSizeChanged { width = it.width }) {
        if (moved) Box(
            Modifier.matchParentSize().padding(horizontal = gutter - 8.dp).clip(RoundedCornerShape(14.dp))
                .background(scheme.surfaceContainer).padding(horizontal = 16.dp),
            contentAlignment = Alignment.CenterEnd,
        ) { Icon(painterResource(LayerIcons.Archive), null, Modifier.size(24.dp), tint = scheme.onSurfaceVariant) }
        Box(
            Modifier.offset { IntOffset(offset.value.roundToInt(), 0) }
                .background(if (moved) scheme.surface else Color.Transparent)
                .draggable(
                    drag, Orientation.Horizontal,
                    // Offsets already count from the start, but drags don't.
                    reverseDirection = LocalLayoutDirection.current == LayoutDirection.Rtl,
                    onDragStopped = { velocity ->
                        if (offset.value < -width * .4f || velocity < -fling && offset.value < 0f) {
                            latest()
                            offset.animateTo(-width.toFloat())
                            delay(1_000) // It's gone from here by now, unless that failed.
                        }
                        offset.animateTo(0f)
                    },
                ),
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
