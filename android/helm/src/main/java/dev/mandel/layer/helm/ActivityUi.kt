package dev.mandel.layer.helm

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.TouchMin

internal val ActivityKind.icon get() = when (this) {
    ActivityKind.Call -> R.drawable.ic_helm_mic
    ActivityKind.Plan -> R.drawable.ic_helm_checklist
    ActivityKind.Alert, ActivityKind.Watch -> LayerIcons.Visibility
    ActivityKind.Board -> LayerIcons.Board
    ActivityKind.Tasks -> LayerIcons.Play
    ActivityKind.Screen -> LayerIcons.Devices
    ActivityKind.Browser -> LayerIcons.Link
}

/** The dot or wheel of what's going on. What's only there to look back at has its kind's icon instead. */
@Composable
private fun ActivityMark(item: ActivitySegment) {
    if (item.presence != Presence.Idle) PresenceMark(item.presence)
    else Icon(painterResource(item.kind.icon), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
}

/**
 * What matters most of [segments], in one pill above the composer, and how many more there are. [newest], when
 * there is one, goes back to the end of the chat. It has a place of its own here, so it's never over the words.
 */
@Composable
internal fun LiveDock(
    segments: List<ActivitySegment>, onOpen: (ActivitySegment) -> Unit, onMore: () -> Unit,
    newest: (() -> Unit)?, modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = segments.isNotEmpty() || newest != null, modifier = modifier,
        enter = expandVertically(tween(180)), exit = shrinkVertically(tween(180)),
    ) {
        // What was last here stays drawn while it leaves, with nothing to press.
        var previous by remember { mutableStateOf(segments) }
        val leaving = segments.isEmpty() && newest == null
        if (!leaving) SideEffect { previous = segments }
        val items = if (leaving) previous else segments
        Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            if (items.isEmpty()) Spacer(Modifier.weight(1f))
            else LivePill(items, onOpen, onMore, !leaving, Modifier.weight(1f))
            if (newest != null) NewestButton(newest)
        }
    }
}

@Composable
private fun NewestButton(onClick: () -> Unit) = Box(
    Modifier.size(TouchMin).clip(CircleShape).clickable(role = Role.Button, onClick = onClick), Alignment.Center,
) {
    val scheme = MaterialTheme.colorScheme
    Box(Modifier.size(40.dp).background(scheme.surfaceContainer, CircleShape).border(1.dp, scheme.outlineVariant, CircleShape), Alignment.Center) {
        Icon(painterResource(R.drawable.ic_helm_down), "Newest", Modifier.size(24.dp), tint = scheme.onSurface)
    }
}

/** 40 dp to look at, 48 dp to touch. */
@Composable
private fun LivePill(
    items: List<ActivitySegment>, onOpen: (ActivitySegment) -> Unit, onMore: () -> Unit, enabled: Boolean, modifier: Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val item = items.first()
    val fill = if (item.selected) scheme.surfaceContainerHigh else scheme.surfaceContainer
    val style = MaterialTheme.typography.labelLarge.tabular
    Row(
        modifier.heightIn(min = TouchMin).drawBehind {
            val inset = 4.dp.toPx()
            val line = 1.dp.toPx()
            val size = Size(size.width, size.height - 2 * inset)
            val radius = CornerRadius(size.height / 2)
            drawRoundRect(fill, Offset(0f, inset), size, radius)
            drawRoundRect(scheme.outlineVariant, Offset(line / 2, inset + line / 2), Size(size.width - line, size.height - line),
                radius, style = Stroke(line))
        }.waitLine(item.wait),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).heightIn(min = TouchMin).clip(PillShape)
                .clickable(enabled = enabled, role = Role.Button) { onOpen(item) }
                .clearAndSetSemantics {
                    contentDescription = item.description
                    role = Role.Button
                    selected = item.selected
                    if (item.presence != Presence.Idle) stateDescription = item.presence.spoken
                    if (item.presence == Presence.NeedsYou || item.presence == Presence.Failed) liveRegion = LiveRegionMode.Polite
                    if (enabled) onClick { onOpen(item); true }
                }
                .padding(start = 12.dp, end = 12.dp),
            Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
        ) {
            ActivityMark(item)
            Text(item.full, Modifier.weight(1f), style = style, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = when (item.presence) {
                    Presence.NeedsYou, Presence.Failed -> item.presence.metaColor
                    Presence.Idle -> scheme.onSurfaceVariant
                    else -> scheme.onSurface
                })
            if (items.size == 1) Icon(painterResource(R.drawable.ic_helm_next), null, Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
        }
        if (items.size > 1) Row(
            Modifier.sizeIn(minWidth = TouchMin, minHeight = TouchMin).clip(PillShape)
                .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Show all", onClick = onMore)
                .semantics(mergeDescendants = true) { contentDescription = "${items.size - 1} more" }
                .padding(horizontal = 10.dp),
            Arrangement.Center, Alignment.CenterVertically,
        ) {
            Text("+${items.size - 1}", Modifier.clearAndSetSemantics {}, style = style, color = scheme.onSurfaceVariant, maxLines = 1)
            Icon(painterResource(R.drawable.ic_helm_next), null, Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
        }
    }
}

/** A thin line at the foot of the pill that runs out as the next check comes. Only drawing reads the time. */
@Composable
private fun Modifier.waitLine(wait: Wait?): Modifier {
    if (wait == null) return this
    val now = remember { mutableLongStateOf(System.currentTimeMillis()) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, wait) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val step = if (wait.until - wait.from <= 60_000) 100L else 1_000L
            do {
                now.longValue = System.currentTimeMillis()
                kotlinx.coroutines.delay(step)
            } while (now.longValue < wait.until)
        }
    }
    val color = HelmTheme.signals.running
    return drawBehind {
        val ends = 20.dp.toPx()
        val y = size.height - 5.dp.toPx()
        val room = (size.width - 2 * ends).coerceAtLeast(0f)
        val length = room * wait.left(now.longValue)
        if (length > 0f) drawLine(color, Offset(ends, y), Offset(ends + length, y), 1.5.dp.toPx(), StrokeCap.Round)
    }
}

/** All that's going on in the chat. [onRestart] is for a watch that has stopped. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ActivitySheet(
    segments: List<ActivitySegment>, notice: WatchNotice?, onOpen: (ActivitySegment) -> Unit,
    onRestart: () -> Unit, onDismissNotice: () -> Unit, dismiss: () -> Unit,
) {
    if (segments.isEmpty()) return LaunchedEffect(Unit) { dismiss() }
    val scheme = MaterialTheme.colorScheme
    ModalBottomSheet(dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = scheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 12.dp)) {
            Text("Activity", Modifier.padding(horizontal = 24.dp, vertical = 8.dp).semantics { heading() },
                style = MaterialTheme.typography.titleLarge)
            for (item in segments) key(item.kind) {
                val alert = item.kind == ActivityKind.Alert
                Column(Modifier.fillMaxWidth()
                    .then(if (alert) Modifier else Modifier.clickable(role = Role.Button) { onOpen(item) })
                    .heightIn(min = 56.dp).padding(horizontal = 24.dp, vertical = 8.dp), Arrangement.Center) {
                    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                        ActivityMark(item)
                        Column(Modifier.weight(1f)) {
                            Text(item.full, style = HelmText.row.tabular, color = scheme.onSurface,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            item.detail?.takeUnless { it in item.full }?.let {
                                Text(it, style = HelmText.rowMeta, color = scheme.onSurfaceVariant)
                            }
                        }
                        if (!alert) Icon(painterResource(R.drawable.ic_helm_next), null, Modifier.size(20.dp), tint = scheme.onSurfaceVariant)
                    }
                    if (alert) Row(Modifier.padding(start = 20.dp)) {
                        if (notice?.kind == WatchNotice.Kind.Ended) TextButton(onRestart, Modifier.heightIn(min = TouchMin)) { Text("Restart") }
                        TextButton(onDismissNotice, Modifier.heightIn(min = TouchMin)) { Text("Dismiss", color = scheme.onSurfaceVariant) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ActivitySheets(
    detail: ActivityDetail?, agent: Agent, watches: List<WatchView>, checklist: Checklist?,
    idle: Boolean, onClear: () -> Unit, dismiss: () -> Unit,
) {
    when (detail) {
        ActivityDetail.Watches -> if (watches.isEmpty()) LaunchedEffect(detail) { dismiss() }
            else WatchSheet(agent, watches, dismiss)
        ActivityDetail.Plan -> if (checklist == null) LaunchedEffect(detail) { dismiss() }
            else ChecklistSheet(checklist, idle, onClear, dismiss)
        ActivityDetail.All, null -> Unit
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChecklistSheet(checklist: Checklist, idle: Boolean, onClear: () -> Unit, dismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Plan", style = MaterialTheme.typography.titleLarge)
                    Text("${checklist.completed} of ${checklist.steps.size} complete",
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
                TextButton(onClick = onClear, enabled = idle) { Text("Clear") }
            }
            HorizontalDivider()
            checklist.steps.forEachIndexed { index, step ->
                val current = index == checklist.currentIndex
                val status = when {
                    step.done -> "Done"
                    current -> "Current"
                    else -> "Pending"
                }
                val tint = if (current) colors.onPrimaryContainer else colors.onSurfaceVariant
                Row(Modifier.fillMaxWidth()
                    .then(if (current) Modifier.background(colors.primaryContainer, RoundedCornerShape(12.dp)) else Modifier)
                    .semantics(mergeDescendants = true) { stateDescription = status }
                    .padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                        if (step.done) Icon(painterResource(LayerIcons.Check), null, Modifier.size(20.dp), tint = tint)
                        else Text("${index + 1}", style = MaterialTheme.typography.labelLarge, color = tint)
                    }
                    Column(Modifier.weight(1f)) {
                        if (current) Text("Current", style = MaterialTheme.typography.labelMedium, color = tint)
                        Text(step.text, style = MaterialTheme.typography.bodyLarge,
                            color = if (current || step.done) tint else colors.onSurface)
                    }
                }
            }
        }
    }
}
