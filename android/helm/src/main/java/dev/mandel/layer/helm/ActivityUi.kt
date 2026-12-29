package dev.mandel.layer.helm

import dev.mandel.layer.helm.web.BrowserTabSummary
import android.text.format.DateFormat
import androidx.compose.ui.platform.LocalContext
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.TouchMin

@Composable
internal fun ChatActivityStripe(
    watches: List<WatchView>,
    group: GroupSummary,
    gutter: Dp,
    onDetail: (ActivityDetail) -> Unit,
    onOpenBoard: () -> Unit,
    boardSelected: Boolean = false,
    checklist: Checklist? = null,
    idle: Boolean = false,
    previewPorts: List<Int> = emptyList(),
    tasks: List<LinuxTask> = emptyList(),
    onTasks: () -> Unit = {},
    call: ActivitySegment? = null, onCall: () -> Unit = {},
    onBrowser: () -> Unit = {},
    onScreen: () -> Unit = {},
    screenLive: Boolean = false, screenSelected: Boolean = false, tasksSelected: Boolean = false,
    browserTabs: List<BrowserTabSummary> = emptyList(), browserSelected: Boolean = false,
) {
    val is24Hour = DateFormat.is24HourFormat(LocalContext.current)
    val now by produceState(System.currentTimeMillis(), tasks) {
        while (tasks.any { it.active }) {
            value = System.currentTimeMillis()
            kotlinx.coroutines.delay(30_000)
        }
    }
    val segments = listOfNotNull(call) + remember(tasks, now, watches, group, is24Hour, boardSelected, checklist, idle, previewPorts, screenLive, screenSelected,
        tasksSelected, browserTabs, browserSelected) {
        activitySegments(watches, group, now, is24Hour, tasks = tasks, boardSelected = boardSelected,
            checklist = checklist, idle = idle, previewPorts = previewPorts,
            screenLive = screenLive, screenSelected = screenSelected, tasksSelected = tasksSelected,
            browserTabs = browserTabs, browserSelected = browserSelected)
    }
    AnimatedVisibility(
        visible = segments.isNotEmpty(),
        enter = expandVertically(tween(180)),
        exit = shrinkVertically(tween(180)),
    ) {
        // Keep the last row measured during the exit animation, with actions disabled.
        var previous by remember { mutableStateOf(segments) }
        if (segments.isNotEmpty()) SideEffect { previous = segments }
        val items = segments.ifEmpty { previous }
        val line = MaterialTheme.colorScheme.outlineVariant
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val inset = minOf(gutter, ((maxWidth - TouchMin * items.size) / 2).coerceAtLeast(0.dp))
            val perRow = (maxWidth / TouchMin).toInt().coerceAtLeast(1)
            Column(Modifier.fillMaxWidth().padding(horizontal = inset).drawBehind {
                drawLine(line, Offset(0f, 0.5f), Offset(size.width, 0.5f))
            }) {
                for (row in items.chunked(perRow)) Row(Modifier.fillMaxWidth()) {
                    for (item in row) key(item.kind) {
                        ActivityButton(item, Modifier.weight(1f), segments.isNotEmpty()) {
                            when (item.kind) {
                                ActivityKind.Call -> onCall()
                                ActivityKind.Plan -> onDetail(ActivityDetail.Plan)
                                ActivityKind.Watch -> onDetail(ActivityDetail.Watches)
                                ActivityKind.Board -> onOpenBoard()
                                ActivityKind.Tasks -> onTasks()
                                ActivityKind.Browser -> onBrowser()
                                ActivityKind.Screen -> onScreen()
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActivityButton(
    item: ActivitySegment, modifier: Modifier, enabled: Boolean, onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val tint = when {
        item.selected -> scheme.onSecondaryContainer
        item.historical -> scheme.onSurfaceVariant
        else -> scheme.primary
    }
    val style = MaterialTheme.typography.labelMedium.tabular
    val measurer = rememberTextMeasurer()
    val icon = when (item.kind) {
        ActivityKind.Call -> R.drawable.ic_helm_mic
        ActivityKind.Plan -> R.drawable.ic_helm_checklist
        ActivityKind.Watch -> LayerIcons.Visibility
        ActivityKind.Board -> LayerIcons.Board
        ActivityKind.Tasks -> LayerIcons.Play
        ActivityKind.Screen -> LayerIcons.Devices
        ActivityKind.Browser -> LayerIcons.Link
    }
    val pill = RoundedCornerShape(10.dp)
    BoxWithConstraints(
        modifier.height(TouchMin)
            .clip(pill)
            .then(if (item.selected) Modifier.background(scheme.secondaryContainer, pill) else Modifier)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .clearAndSetSemantics {
                contentDescription = item.description
                selected = item.selected
                if (item.ready) liveRegion = LiveRegionMode.Polite
            },
        contentAlignment = Alignment.Center,
    ) {
        val label = with(LocalDensity.current) {
            val gap = 6.dp.roundToPx()
            val dot = if (item.ready) 4.dp.roundToPx() + 6.dp.roundToPx() else 0
            val available = constraints.maxWidth - 32.dp.roundToPx() - dot
            item.label { text ->
                val size = measurer.measure(text, style, softWrap = false).size
                val width = if (text.isEmpty()) 0 else gap + size.width
                width <= available && size.height <= constraints.maxHeight &&
                    !text.contains('\n')
            }
        }
        Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(icon), null, Modifier.size(16.dp), tint = tint)
            if (!label.isNullOrEmpty()) {
                Spacer(Modifier.width(6.dp))
                Text(label, style = style, color = tint, maxLines = 1, softWrap = false)
            }
            if (item.ready) {
                Spacer(Modifier.width(4.dp))
                Box(Modifier.size(6.dp).background(tint, CircleShape))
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
        null -> Unit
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
