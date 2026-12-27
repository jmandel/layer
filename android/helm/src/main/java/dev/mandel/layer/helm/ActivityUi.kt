package dev.mandel.layer.helm

import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import kotlinx.coroutines.delay

@Composable
internal fun ChatActivityStripe(
    watch: LiveWatchView?,
    group: GroupSummary,
    waits: List<Plan>,
    is24Hour: Boolean,
    gutter: Dp,
    onDetail: (ActivityDetail) -> Unit,
    onOpenBoard: () -> Unit,
) {
    val segments = remember(watch, group, waits, is24Hour) {
        activitySegments(watch, group, waits, System.currentTimeMillis(), is24Hour)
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
            Row(Modifier.padding(horizontal = inset).fillMaxWidth().drawBehind {
                drawLine(line, Offset(0f, 0.5f), Offset(size.width, 0.5f))
            }) {
                items.forEach { item ->
                    key(item.kind) {
                        ActivityButton(item, items.size, Modifier.weight(1f), segments.isNotEmpty()) {
                            when (item.kind) {
                                ActivityKind.Watch -> watch?.let { onDetail(ActivityDetail.Watch(it.token)) }
                                ActivityKind.Board -> onOpenBoard()
                                ActivityKind.Waits -> onDetail(ActivityDetail.Waits)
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
    item: ActivitySegment, count: Int, modifier: Modifier, enabled: Boolean, onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val tint = if (item.historical) scheme.onSurfaceVariant else scheme.primary
    val style = MaterialTheme.typography.labelMedium.tabular
    val measurer = rememberTextMeasurer()
    val icon = when (item.kind) {
        ActivityKind.Watch -> LayerIcons.Visibility
        ActivityKind.Board -> LayerIcons.Board
        ActivityKind.Waits -> LayerIcons.Clock
    }
    BoxWithConstraints(
        modifier.height(TouchMin).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .clearAndSetSemantics {
                contentDescription = item.description
                if (item.ready) liveRegion = LiveRegionMode.Polite
            },
        contentAlignment = Alignment.Center,
    ) {
        // Reserve the widest possible watch duration so ticks never change the layout.
        val label = with(LocalDensity.current) {
            val gap = 8.dp.roundToPx()
            val dot = if (item.ready) 4.dp.roundToPx() + 6.dp.roundToPx() else 0
            val timer = item.deadline?.let { measurer.measure("10:00", style, softWrap = false).size }
            val available = constraints.maxWidth - 20.dp.roundToPx() - dot -
                (if (timer == null) 0 else gap + timer.width)
            item.label(count) { text ->
                val size = measurer.measure(text, style, softWrap = false).size
                val width = if (text.isEmpty()) 0 else gap + size.width
                width <= available && maxOf(size.height, timer?.height ?: 0) <= constraints.maxHeight &&
                    !text.contains('\n')
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(icon), null, Modifier.size(20.dp), tint = tint)
            if (!label.isNullOrEmpty()) {
                Spacer(Modifier.width(8.dp))
                Text(label, style = style, color = tint, maxLines = 1, softWrap = false)
            }
            if (label != null && item.deadline != null) {
                Spacer(Modifier.width(8.dp))
                if (count == 1 && label.isNotEmpty()) Spacer(Modifier.weight(1f))
                WatchCountdown(item.deadline)
            }
            if (item.ready) {
                Spacer(Modifier.width(4.dp))
                Box(Modifier.size(6.dp).background(tint, CircleShape))
            }
        }
    }
}

@Composable
internal fun WatchCountdown(deadline: Long) {
    val seconds by produceState(remainingSeconds(deadline, SystemClock.elapsedRealtime()), deadline) {
        while (true) {
            val now = SystemClock.elapsedRealtime()
            value = remainingSeconds(deadline, now)
            if (value == 0L) break
            delay((deadline - now - 1) % 1000 + 1)
        }
    }
    Text(countdownText(seconds), style = MaterialTheme.typography.labelMedium.tabular,
        color = MaterialTheme.colorScheme.primary, maxLines = 1, softWrap = false)
}

@Composable
internal fun ActivitySheets(
    detail: ActivityDetail?, agent: Agent, watch: LiveWatchView?, waits: List<Plan>,
    dismiss: () -> Unit, onOpenJob: (String) -> Unit,
) {
    when {
        detail == null -> Unit
        detail is ActivityDetail.Watch && watch != null && watch.token == detail.token ->
            key(detail.token) { WatchSheet(agent, watch, dismiss) }
        detail == ActivityDetail.Waits && waits.isNotEmpty() -> WaitsSheet(waits, dismiss, onOpenJob)
        else -> LaunchedEffect(detail) { dismiss() }
    }
}
