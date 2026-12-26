package dev.mandel.layer.helm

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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.helm.CompactionSummary.Kind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

private val TextStyle.tabular get() = copy(fontFeatureSettings = "tnum")
private fun count(n: Int) = String.format(Locale.US, "%,d", n)
private fun short(n: Int) = if (n < 1000) n.toString() else
    String.format(Locale.US, "%.1f", n / 1000.0).removeSuffix(".0") + "k"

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
internal fun CompactionRow(e: Entry, branch: CompactionSummary.Branch, index: Int) {
    // The prefix belongs to this immutable branch entry. Streaming the tail doesn't invalidate it.
    val summary by produceState<CompactionSummary?>(null, e, index) {
        value = withContext(Dispatchers.Default) { CompactionSummary.from(e, branch, index) }
    }
    var open by rememberSaveable(e.id) { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val title = when (summary?.kind) {
        Kind.Nudge -> "Checked chat size"
        Kind.AutoTrimmed -> "Auto-trimmed chat memory"
        null -> "Chat memory"
        else -> "Compacted chat memory"
    }
    Column {
        Row(Modifier.disclosure(open) { open = !open }.padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_helm_compact), null, Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
            Column(Modifier.weight(1f)) {
                Text(title, style = type.bodyMedium)
                val subtitle = remember(summary) { summary?.subtitle() }
                Text(subtitle.orEmpty(), style = type.bodySmall.tabular, color = scheme.onSurfaceVariant)
            }
            DisclosureIcon(open)
        }
        if (open) CompactionCard(summary, e.carry)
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
internal fun CompactionCard(summary: CompactionSummary?, carry: String?) {
    val scheme = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val accent = if (summary?.kind == Kind.AutoTrimmed || summary?.kind == Kind.Nudge) scheme.tertiary else scheme.primary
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
                    summary.afterTokens?.let { Text("${count(it)} tokens at check", style = type.labelLarge.tabular) }
                    Disclosure("Full context check") { SelectionContainer { Text(summary.nudge, style = type.bodySmall.tabular) } }
                } else {
                    Measurements(summary, accent)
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
private fun Measurements(summary: CompactionSummary, accent: Color) {
    val scheme = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val before = summary.beforeTokens
    val after = summary.afterTokens
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        @Composable fun measurement(label: String, tokens: Int?, bytes: Int?) {
            if (tokens == null && bytes == null) return
            Column(Modifier.padding(end = 8.dp)) {
                Text(label, style = type.labelMedium, color = scheme.onSurfaceVariant)
                tokens?.let { Text("${count(it)} tokens", style = type.titleSmall.tabular) }
                bytes?.let { Text(requestSize(it), style = type.bodySmall.tabular, color = scheme.onSurfaceVariant) }
            }
        }
        measurement("Before", before, summary.beforeBytes)
        measurement("After", after, summary.afterBytes)
    }
    if (before != null && after != null && after < before) {
        Box(Modifier.fillMaxWidth().height(12.dp).clip(CircleShape).background(scheme.outlineVariant)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(after.toFloat() / before).background(accent))
        }
        Text("${count(before - after)} tokens saved", Modifier.fillMaxWidth(), textAlign = TextAlign.End, style = type.labelLarge.tabular)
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
