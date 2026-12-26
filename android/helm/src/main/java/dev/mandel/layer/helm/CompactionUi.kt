package dev.mandel.layer.helm

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.helm.CompactionSummary.Kind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

private val TextStyle.tabular get() = copy(fontFeatureSettings = "tnum")
private fun count(n: Int) = String.format(Locale.US, "%,d", n)
private fun short(n: Int) = when {
    n >= 1_000_000 -> String.format(Locale.US, "%.1f", n / 1_000_000.0).removeSuffix(".0") + "M"
    n >= 1_000 -> String.format(Locale.US, "%.1f", n / 1_000.0).removeSuffix(".0") + "k"
    else -> n.toString()
}
private fun percentOf(tokens: Int, window: Int): String {
    val pct = (100.0 * tokens / window).roundToInt()
    return if (pct == 0 && tokens > 0) "<1%" else "$pct%"
}

private fun CompactionSummary.subtitle() = buildList {
    val before = beforeTokens
    val after = afterTokens
    when {
        before != null && after != null -> {
            val reduction = savedPercent?.takeIf { it > 0 }?.let { " (−$it%)" }.orEmpty()
            add("${short(before)} → ${short(after)} tokens$reduction")
        }
        after != null -> add("${short(after)} tokens" + if (kind == Kind.Nudge) "" else " after")
        before != null -> add("${short(before)} tokens before")
    }
    when (kind) {
        Kind.AutoTrimmed, Kind.Trimmed -> add("Trimmed ${outputs.size} " + if (outputs.size == 1) "output" else "outputs")
        Kind.Nudge -> add("Context check")
        else -> add(kind.label)
    }
}.joinToString(" · ")

@Composable
internal fun CompactionRow(
    e: Entry,
    branch: CompactionSummary.Branch,
    index: Int,
    open: Boolean,
    fallbackWindowTokens: Int? = null,
    onToggle: () -> Unit,
) {
    // The prefix belongs to this immutable branch entry. Streaming the tail doesn't invalidate it.
    val summary by produceState<CompactionSummary?>(null, e, index) {
        value = withContext(Dispatchers.Default) { CompactionSummary.from(e, branch, index) }
    }
    val scheme = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val title = when (summary?.kind) {
        Kind.Nudge -> "Checked chat size"
        Kind.AutoTrimmed -> "Auto-trimmed chat memory"
        null -> "Chat memory"
        else -> "Compacted chat memory"
    }
    Column {
        Row(Modifier.disclosure(open, onToggle).padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_helm_compact), null, Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
            Column(Modifier.weight(1f)) {
                Text(title, style = type.bodyMedium)
                val subtitle = remember(summary) { summary?.subtitle() }
                Text(subtitle.orEmpty(), style = type.bodySmall.tabular, color = scheme.onSurfaceVariant)
            }
            DisclosureIcon(open)
        }
        if (open) CompactionCard(summary, e.carry, fallbackWindowTokens)
    }
}

private fun Modifier.disclosure(open: Boolean, toggle: () -> Unit) = fillMaxWidth()
    .semantics { stateDescription = if (open) "Expanded" else "Collapsed" }
    .clickable(role = Role.Button, onClick = toggle).heightIn(min = 48.dp)

@Composable
private fun DisclosureIcon(open: Boolean) {
    Icon(painterResource(LayerIcons.Back), null, Modifier.size(18.dp).rotate(if (open) 90f else -90f),
        tint = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Disclosure(label: String, content: @Composable () -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.disclosure(open) { open = !open }, verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge.tabular,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        DisclosureIcon(open)
    }
    if (open) content()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CompactionCard(summary: CompactionSummary?, carry: String?, fallbackWindowTokens: Int? = null) {
    val scheme = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val accent = if (summary?.kind == Kind.AutoTrimmed || summary?.kind == Kind.Nudge) scheme.tertiary else scheme.primary
    val windowTokens = summary?.windowTokens ?: fallbackWindowTokens?.takeIf { it > 0 }
    Surface(Modifier.fillMaxWidth().padding(bottom = 8.dp), shape = RoundedCornerShape(16.dp), color = scheme.surfaceContainer) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (summary != null) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(painterResource(R.drawable.ic_helm_compact), null, Modifier.size(24.dp), tint = accent)
                        Surface(shape = RoundedCornerShape(50), color = scheme.surfaceContainerHighest) {
                            Text(summary.kind.label, Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = type.labelLarge)
                        }
                    }
                    summary.savedPercent?.takeIf { it > 0 }?.let {
                        Surface(shape = RoundedCornerShape(50), color = scheme.secondaryContainer, contentColor = scheme.onSecondaryContainer) {
                            Text("−$it%", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = type.labelLarge.tabular)
                        }
                    }
                }
                if (summary.nudge != null) {
                    val threshold = summary.threshold
                    val trigger = when {
                        threshold > 0 && (summary.afterTokens ?: 0) >= threshold ->
                            "The chat reached the ${count(threshold)} token threshold."
                        (summary.afterBytes ?: 0) >= Room(Room.UNKNOWN).bytes.first ->
                            "The request reached ${requestSize(summary.afterBytes!!)}."
                        else -> "The chat was getting long."
                    }
                    Text("$trigger Helm asked the model to review older entries.", style = type.bodyMedium.tabular)
                    if (summary.afterTokens != null) {
                        WindowBar(nowTokens = summary.afterTokens, wasTokens = null, windowTokens = windowTokens, accent = accent, nowLabel = "At check")
                    }
                    Disclosure("Full context check") { SelectionContainer { Text(summary.nudge, style = type.bodySmall.tabular) } }
                } else {
                    Measurements(summary, windowTokens, accent)
                    Breakdown(summary)
                }
            }
            val tool = summary?.tool
            if (tool != null || (summary?.nudge == null && carry != null)) {
                Disclosure("Raw details") {
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (tool != null) {
                                CodeBox("${tool.name} ${tool.args}")
                                CodeBox(tool.output)
                            } else CodeBox(carry.orEmpty())
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Measurements(summary: CompactionSummary, windowTokens: Int?, accent: Color) {
    val scheme = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val before = summary.beforeTokens
    val after = summary.afterTokens
    if (before != null || after != null) {
        WindowBar(nowTokens = after, wasTokens = before, windowTokens = windowTokens, accent = accent)
    }
    val beforeBytes = summary.beforeBytes
    val afterBytes = summary.afterBytes
    if (beforeBytes != null || afterBytes != null) {
        val wire = when {
            beforeBytes != null && afterBytes != null -> "Request size: ${requestSize(beforeBytes)} → ${requestSize(afterBytes)}"
            afterBytes != null -> "Request size after: ${requestSize(afterBytes)}"
            else -> "Request size before: ${requestSize(beforeBytes!!)}"
        }
        Text(wire, style = type.bodySmall.tabular, color = scheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WindowBar(
    nowTokens: Int?,
    wasTokens: Int?,
    windowTokens: Int?,
    accent: Color,
    nowLabel: String = "To",
) {
    val scheme = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val freedColor = accent.copy(alpha = 0.28f)
    val wasMarkerColor = accent.copy(alpha = 0.80f)
    val trackColor = scheme.surfaceContainerHighest
    val trackBorder = scheme.outlineVariant.copy(alpha = 0.65f)
    val scale = maxOf(windowTokens ?: 0, wasTokens ?: 0, nowTokens ?: 0)
    val saved = if (wasTokens != null && nowTokens != null && wasTokens > nowTokens) wasTokens - nowTokens else null
    val savedPct = if (saved != null && wasTokens != null && wasTokens > 0) (100.0 * saved / wasTokens).roundToInt().coerceIn(0, 100) else null

    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        @Composable fun stat(label: String, tokens: Int, fill: Color, border: Color? = null) {
            val pct = windowTokens?.let { " · ${percentOf(tokens, it)}" }.orEmpty()
            Column(Modifier.padding(end = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(fill).let { m ->
                        if (border != null) m.border(1.dp, border, CircleShape) else m
                    })
                    Text(label, style = type.labelMedium, color = scheme.onSurfaceVariant)
                }
                Text("${count(tokens)} tokens$pct", style = type.titleSmall.tabular)
            }
        }
        wasTokens?.let { stat("From", it, freedColor, wasMarkerColor) }
        nowTokens?.let { stat(nowLabel, it, accent) }
    }

    if (scale > 0 && (windowTokens != null || (wasTokens != null && nowTokens != null))) {
        val description = buildString {
            when {
                wasTokens != null && nowTokens != null -> append("Context reduced from ${count(wasTokens)} to ${count(nowTokens)}")
                nowTokens != null -> append("Context at ${count(nowTokens)}")
                wasTokens != null -> append("Context was ${count(wasTokens)}")
            }
            if (windowTokens != null) append(" of ${count(windowTokens)} token window") else append(" tokens")
            if (saved != null) append(", ${count(saved)} tokens saved")
        }
        val exceeded = windowTokens != null && scale > windowTokens
        Canvas(
            Modifier.fillMaxWidth().height(14.dp).clip(CircleShape)
                .background(trackColor)
                .semantics { contentDescription = description }
        ) {
            val minSegment = 3.dp.toPx()
            val afterW = if (nowTokens != null && nowTokens > 0) {
                maxOf(size.width * (nowTokens.toFloat() / scale), minSegment).coerceAtMost(size.width)
            } else 0f
            val beforeW = if (wasTokens != null && wasTokens > 0) {
                val raw = maxOf(size.width * (wasTokens.toFloat() / scale), minSegment)
                val padded = if (nowTokens != null && wasTokens > nowTokens) maxOf(raw, afterW + minSegment) else raw
                padded.coerceAtMost(size.width)
            } else 0f

            if (beforeW > 0f) {
                drawRect(freedColor, topLeft = Offset.Zero, size = Size(beforeW, size.height))
            }
            if (afterW > 0f) {
                drawRect(accent, topLeft = Offset.Zero, size = Size(afterW, size.height))
            }
            if (beforeW > 0f && beforeW < size.width - 1.dp.toPx()) {
                drawLine(wasMarkerColor, Offset(beforeW, 0f), Offset(beforeW, size.height), strokeWidth = 1.5.dp.toPx())
            }
            if (exceeded) {
                val limitX = (size.width * (windowTokens!!.toFloat() / scale)).coerceIn(1.dp.toPx(), size.width - 1.dp.toPx())
                drawLine(scheme.error, Offset(limitX, 0f), Offset(limitX, size.height), strokeWidth = 2.dp.toPx())
            }
            val stroke = 1.dp.toPx()
            val inset = stroke / 2f
            val radius = (size.height - stroke) / 2f
            drawRoundRect(
                color = trackBorder,
                topLeft = Offset(inset, inset),
                size = Size(size.width - stroke, size.height - stroke),
                cornerRadius = CornerRadius(radius, radius),
                style = Stroke(stroke),
            )
        }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                saved?.let {
                    val pct = savedPct?.takeIf { p -> p > 0 }?.let { p -> " (−$p%)" }.orEmpty()
                    "Saved ${count(it)}$pct"
                } ?: if (windowTokens != null) "0" else "",
                style = type.labelMedium.tabular,
                color = scheme.onSurfaceVariant,
            )
            Text(
                when {
                    windowTokens == null -> "Window unknown"
                    exceeded -> "${short(windowTokens)} window (exceeded)"
                    else -> "${short(windowTokens)} window"
                },
                style = type.labelMedium.tabular,
                color = if (exceeded) scheme.error else scheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Breakdown(summary: CompactionSummary) {
    val scheme = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val spans = summary.spans
    val outputs = summary.outputs
    if (spans.isNotEmpty()) {
        val total = if (spans.all { it.count != null }) spans.sumOf { it.count!! } else null
        val sections = if (spans.size == 1) "1 section" else "${spans.size} sections"
        Text("$sections summarized" + when (total) {
            null -> ""
            1 -> " · 1 entry"
            else -> " · $total entries"
        }, style = type.labelLarge.tabular)
    }
    if (outputs.isNotEmpty()) {
        Text(if (outputs.size == 1) "1 tool output trimmed" else "${outputs.size} tool outputs trimmed", style = type.labelLarge.tabular)
    }
    for (span in spans) {
        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = scheme.surface) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val range = when (span.count) {
                    null -> ""
                    1 -> " · entry ${span.fromSeq}"
                    else -> " · entries ${span.fromSeq}–${span.toSeq}"
                }
                Text("Summary$range", style = type.labelMedium.tabular, color = scheme.onSurfaceVariant)
                SelectionContainer { Text(span.note, style = type.bodyMedium.tabular) }
            }
        }
    }
    @Composable fun output(title: String) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.padding(top = 8.dp).size(4.dp).background(scheme.onSurfaceVariant, CircleShape))
            Text(title, style = type.bodyMedium.tabular)
        }
    }
    outputs.take(4).forEach { output(it) }
    if (outputs.size > 4) Disclosure("${outputs.size - 4} more trimmed outputs") {
        outputs.drop(4).forEach { output(it) }
    }
}
