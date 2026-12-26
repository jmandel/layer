package dev.mandel.layer.helm

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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

internal fun CompactionSummary.deltaLabel(): String? {
    val before = beforeTokens
    val after = afterTokens
    return when {
        before != null && after != null -> {
            val saved = (before - after).takeIf { it > 0 }
            val pct = savedPercent?.takeIf { it > 0 }
            val delta = when {
                saved != null && pct != null -> " (−${short(saved)}, −$pct%)"
                saved != null -> " (−${short(saved)})"
                pct != null -> " (−$pct%)"
                else -> ""
            }
            "${short(before)} → ${short(after)} tokens$delta"
        }
        after != null -> "${short(after)} tokens" + if (kind == Kind.Nudge) "" else " after"
        before != null -> "${short(before)} tokens before"
        else -> null
    }
}

private fun CompactionSummary.subtitle() = buildList {
    deltaLabel()?.let(::add)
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

@Composable
internal fun CompactionCard(summary: CompactionSummary?, carry: String?, fallbackWindowTokens: Int? = null) {
    val scheme = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val accent = if (summary?.kind == Kind.AutoTrimmed || summary?.kind == Kind.Nudge) scheme.tertiary else scheme.primary
    val windowTokens = summary?.windowTokens ?: fallbackWindowTokens?.takeIf { it > 0 }
    Surface(Modifier.fillMaxWidth().padding(bottom = 8.dp), shape = RoundedCornerShape(16.dp), color = scheme.surfaceContainer) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (summary != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(painterResource(R.drawable.ic_helm_compact), null, Modifier.size(20.dp), tint = accent)
                    Surface(shape = RoundedCornerShape(50), color = scheme.surfaceContainerHighest) {
                        Text(summary.kind.label, Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = type.labelLarge)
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

@Composable
internal fun WindowBar(
    nowTokens: Int?,
    wasTokens: Int?,
    windowTokens: Int?,
    accent: Color,
    nowLabel: String = "After",
) {
    val scheme = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val beforeFill = accent.copy(alpha = 0.38f)
    val trackColor = scheme.surfaceContainerHighest
    val scale = maxOf(windowTokens ?: 0, wasTokens ?: 0, nowTokens ?: 0)
    val saved = if (wasTokens != null && nowTokens != null && wasTokens > nowTokens) wasTokens - nowTokens else null
    val savedPct = if (saved != null && wasTokens != null && wasTokens > 0) (100.0 * saved / wasTokens).roundToInt().coerceIn(0, 100) else null
    val deltaText = when {
        saved != null && savedPct != null && savedPct > 0 -> "−${short(saved)} (−$savedPct%)"
        saved != null -> "−${short(saved)}"
        else -> null
    }
    val exceeded = windowTokens != null && scale > windowTokens
    val description = buildString {
        when {
            wasTokens != null && nowTokens != null -> append("Context reduced from ${count(wasTokens)} to ${count(nowTokens)}")
            nowTokens != null -> append("Context at ${count(nowTokens)}")
            wasTokens != null -> append("Context was ${count(wasTokens)}")
        }
        if (windowTokens != null) append(" of ${count(windowTokens)} token window") else append(" tokens")
        if (saved != null) append(", ${count(saved)} tokens saved")
    }

    @Composable
    fun barTrack(tokens: Int, fill: Color) {
        if (scale <= 0) return
        Canvas(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape).background(trackColor)) {
            val minSeg = 3.dp.toPx()
            val w = if (tokens > 0) maxOf(size.width * (tokens.toFloat() / scale), minSeg).coerceAtMost(size.width) else 0f
            if (w > 0f) {
                drawRoundRect(fill, topLeft = Offset.Zero, size = Size(w, size.height), cornerRadius = CornerRadius(size.height / 2f, size.height / 2f))
            }
            if (exceeded) {
                val limitX = (size.width * (windowTokens!!.toFloat() / scale)).coerceIn(1.dp.toPx(), size.width - 1.dp.toPx())
                drawLine(scheme.error, Offset(limitX, 0f), Offset(limitX, size.height), strokeWidth = 1.5.dp.toPx())
            }
        }
    }

    Column(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = description },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (wasTokens != null) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val pct = windowTokens?.let { " · ${percentOf(wasTokens, it)}" }.orEmpty()
                    Text("Before", style = type.labelMedium, color = scheme.onSurfaceVariant)
                    Spacer(Modifier.width(8.dp))
                    Text("${short(wasTokens)}$pct", style = type.labelMedium.tabular, color = scheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                    if (nowTokens == null && windowTokens != null) {
                        Text("${short(windowTokens)} window", style = type.labelSmall.tabular, color = scheme.onSurfaceVariant)
                    }
                }
                barTrack(wasTokens, beforeFill)
            }
        }
        if (nowTokens != null) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val pct = windowTokens?.let { " · ${percentOf(nowTokens, it)}" }.orEmpty()
                    Text(nowLabel, style = type.labelMedium, color = scheme.onSurface)
                    Spacer(Modifier.width(8.dp))
                    Text("${short(nowTokens)}$pct", style = type.labelMedium.tabular, color = scheme.onSurface, modifier = Modifier.weight(1f))
                    if (deltaText != null) {
                        Text(deltaText, style = type.labelMedium.tabular, color = accent)
                    }
                }
                barTrack(nowTokens, accent)
            }
        }
        if (windowTokens != null) {
            Text(
                if (exceeded) "${short(windowTokens)} context window (exceeded)" else "${short(windowTokens)} context window",
                style = type.labelSmall.tabular,
                color = if (exceeded) scheme.error else scheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.End),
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
