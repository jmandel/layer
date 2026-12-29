package dev.mandel.layer.helm

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.design.TwoPaneMin

internal fun PaneRect.modifier() = Modifier.absoluteOffset(x.dp, y.dp).size(width.dp, height.dp).clipToBounds()

internal class SplitPosition(initial: Float) {
    var target by mutableFloatStateOf(initial)
    var drag by mutableStateOf<Float?>(null)
    var animate by mutableStateOf(false)
}

@Composable
internal fun rememberSplitPosition(lanes: Lanes): SplitPosition = rememberSaveable(
    lanes, saver = androidx.compose.runtime.saveable.Saver<SplitPosition, Float>(
        save = { it.target }, restore = { SplitPosition(it) },
    ),
) { SplitPosition(if (lanes == Lanes.Threads) SIDEBAR else BALANCED) }

@Composable
internal fun BoxWithConstraintsScope.workspaceLayout(
    posture: Posture?, lanes: Lanes, position: SplitPosition, sideChat: Boolean = false,
): PaneLayout {
    val density = LocalDensity.current
    val inset = WindowInsets.statusBars.getTop(density) / density.density
    val threads = lanes == Lanes.Threads
    fun layout(fraction: Float?) = resolvePaneLayout(maxWidth.value, maxHeight.value, TwoPaneMin.value,
        threads, fraction, posture, density.density, inset)
    val balanced = layout(null)
    if (!balanced.split || balanced.fixed) return balanced
    val target = if (position.target == BALANCED) balanced.center else position.target
    val animated by key(position) {
        animateFloatAsState(
            position.drag ?: target,
            tween(if (position.drag == null && position.animate) 160 else 0),
            label = "Divider",
        )
    }
    val fraction = position.drag ?: animated
    return layout(fraction)
}

@Composable
internal fun WorkspaceDivider(layout: PaneLayout, lanes: Lanes, position: SplitPosition, onCollapse: () -> Unit) {
    val line = layout.divider ?: return
    val colors = MaterialTheme.colorScheme
    val side = requireNotNull(layout.secondary)
    if (side.width > 0) Box(line.modifier().background(colors.outlineVariant))
    if (layout.fixed) return

    val threads = lanes == Lanes.Threads
    val extent = layout.primary.width + side.width
    val pixels = extent * LocalDensity.current.density
    val sidebar = minOf(if (threads) SIDEBAR else 0.30f, layout.center)
    val maxFraction = if (threads) layout.center else maxOf(layout.center, ((extent - MIN_PRIMARY_DP) / extent).coerceAtLeast(layout.center))
    val minOpen = if (threads) 0.16f else 0.26f
    val collapsed = side.width == 0f && position.drag == null
    val label = when (lanes) {
        Lanes.Threads -> "threads"
        Lanes.Companion -> "companion"
        Lanes.Home -> "wall"
    }
    fun settle(fraction: Float, animate: Boolean) {
        position.animate = animate
        position.drag = null
        position.target = if (fraction == layout.center) BALANCED else fraction
        if (fraction == 0f) onCollapse()
    }
    DisposableEffect(position) { onDispose { position.drag = null } }
    val state = rememberDraggableState { delta ->
        val current = position.drag ?: (side.width / extent)
        position.drag = (current + (if (threads) delta else -delta) / pixels).coerceIn(0f, maxFraction)
    }
    val center = line.x + line.width / 2
    val left = (center - 24).coerceIn(0f, extent - 47)
    Box(
        Modifier.absoluteOffset(left.dp, (line.height / 2 - 36).dp).size(TouchMin, 72.dp)
            .draggable(state, Orientation.Horizontal, onDragStopped = {
                val value = position.drag ?: return@draggable
                val settled = settleFraction(value, minOpen = minOpen, maxOpen = maxFraction)
                settle(settled, animate = settled == 0f)
            })
            .clickable { settle(if (collapsed) sidebar else 0f, animate = true) }
            .semantics {
                contentDescription = if (collapsed) "Show $label" else "Collapse $label"
                customActions = listOf(
                    CustomAccessibilityAction("Sidebar") { settle(sidebar, animate = true); true },
                    CustomAccessibilityAction("Equal panes") { settle(layout.center, animate = true); true },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        if (collapsed) Surface(shape = CircleShape, color = colors.secondaryContainer) {
            Text(if (threads) "›" else "‹", Modifier.padding(horizontal = 10.dp), style = MaterialTheme.typography.titleLarge)
        } else Box(Modifier.absoluteOffset((center - left - 24).dp).size(5.dp, 36.dp)
            .background(if (position.drag == null) colors.outline else colors.primary, CircleShape))
    }
}

@Composable
internal fun ThreadList(heads: List<Head>, selected: String, onChat: (String?) -> Unit) {
    val ctx = LocalContext.current
    val runs by ctx.agent.runs.collectAsState()
    val jobList by ctx.jobs.list.collectAsState()
    val liveStates = rememberChatLiveStates(ctx.agent, jobList, heads, runs)
    val counts = remember(heads, liveStates) { chatFilterCounts(heads, liveStates) }
    var filter by rememberSaveable { mutableStateOf(ChatFilter.All) }
    val shown = remember(heads, filter, liveStates) {
        val visible = chatSections(heads, searching = false).let { it.pinned + it.recent }
        if (filter == ChatFilter.All) visible else visible.filter { liveStates[it.id]?.matches(filter) == true }
    }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Threads", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            LayerIconButton(LayerIcons.Add, "New chat", { onChat(null) })
        }
        ChatFilterBar(filter, counts, { filter = it }, Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
        LazyColumn {
            if (shown.isEmpty() && filter != ChatFilter.All) item("empty") {
                Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(filter.emptyLabel, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    TextButton({ filter = ChatFilter.All }) { Text("Show all") }
                }
            }
            items(shown, key = { it.id }) { head ->
                val active = head.id == selected
                Column(Modifier.fillMaxWidth().background(if (active) colors.secondaryContainer else colors.surface)
                    .selectable(active) { if (!active) onChat(head.id) }
                    .heightIn(min = TouchMin).padding(12.dp)) {
                    Text(head.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall,
                        color = if (active) colors.onSecondaryContainer else colors.onSurface)
                    if (head.summary.isNotBlank()) Text(head.summary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    ChatIndicatorsRow(liveStates[head.id]?.indicators.orEmpty(), Modifier.padding(top = 4.dp))
                }
            }
        }
    }
}
