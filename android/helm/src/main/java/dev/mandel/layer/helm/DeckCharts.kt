package dev.mandel.layer.helm

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import java.time.Instant
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToLong

@Composable
private fun Bento(label: String, modifier: Modifier = Modifier, open: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(modifier.fillMaxWidth(), shape = TileShape, color = scheme.surfaceContainerLow) {
        val action = if (open == null) Modifier else Modifier.clickable(onClick = open)
        Column(action.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium.tabular, color = scheme.onSurfaceVariant)
            content()
        }
    }
}

@Composable
private fun Axis(labels: List<String>, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        for (label in labels) Text(label, style = MaterialTheme.typography.labelSmall.tabular,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Bars(buckets: List<List<Long>>, colors: List<Color>, height: Dp, description: String) {
    val empty = MaterialTheme.colorScheme.surfaceContainerHighest
    val max = buckets.maxOfOrNull { it.sum() }?.coerceAtLeast(1) ?: 1L
    Canvas(Modifier.fillMaxWidth().height(height).semantics { contentDescription = description }) {
        val step = size.width / buckets.size.coerceAtLeast(1)
        val width = step * .72f
        buckets.forEachIndexed { i, parts ->
            val left = step * (i + .14f)
            var bottom = size.height
            if (parts.sum() == 0L) {
                drawRect(empty, Offset(left, bottom - 3.dp.toPx()), Size(width, 3.dp.toPx()))
            }
            parts.forEachIndexed { index, value ->
                val h = size.height * value / max
                bottom -= h
                drawRect(colors[index], Offset(left, bottom), Size(width, h))
            }
        }
    }
}

@Composable
internal fun ActivityCard(data: ActivitySnapshot, clock: Boolean, compact: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val hours = if (compact) data.today else data.hourly
    val turns = hours.sumOf { it.turns }
    val tools = hours.sumOf { it.toolCalls }
    val summary = buildList {
        add(pluralize(turns, "turn"))
        if (!compact) add(pluralize(data.activeChats24h, "chat"))
        add(pluralize(tools, "tool"))
    }.joinToString(" · ")
    Bento(if (compact) "TODAY" else "ACTIVITY · 24 h") {
        Text(if (!compact && turns == 0) "No chat activity in 24 h" else summary,
            style = MaterialTheme.typography.titleMedium.tabular)
        val bars = hours.map {
            if (compact) listOf(it.turns.toLong(), it.toolCalls.toLong()) else listOf(it.turns.toLong())
        }
        val peak = hours.maxByOrNull { it.turns }?.takeIf { it.turns > 0 }
        val detail = peak?.let { ". Most turns at ${formatClockTime(it.startedAt, is24Hour = clock)}" }.orEmpty()
        Bars(bars, listOf(scheme.primary, scheme.secondary), if (compact) 24.dp else 72.dp,
            "Hourly activity, $summary, ${hours.sumOf { it.modelCalls }} model calls$detail")
        if (!compact) Axis(hours.filterIndexed { i, _ -> i % 6 == 0 }.map {
            val hour = Instant.ofEpochMilli(it.startedAt).atZone(ZoneId.systemDefault()).hour
            if (clock) hour.toString().padStart(2, '0') else "${(hour + 11) % 12 + 1}${if (hour < 12) "a" else "p"}"
        } + "Now")
    }
}

@Composable
internal fun NextUp(deck: Deck, now: Long, clock: Boolean, job: (String) -> Unit, routines: () -> Unit,
    modifier: Modifier = Modifier) {
    val wakes = deck.wakes.filter { it.at > now }
    val next = wakes.firstOrNull()
    Bento("NEXT UP", modifier, { next?.let { job(it.job) } ?: routines() }) {
        if (next != null) {
            val whenDue = formatHumanTime(next.at, now, is24Hour = clock)
            Text(whenDue.substringAfterLast(" · "), style = MaterialTheme.typography.headlineMedium.tabular)
            if (" · " in whenDue) Text(whenDue.substringBeforeLast(" · "), style = MaterialTheme.typography.labelMedium)
            Text(next.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        } else Text("No scheduled wake", style = MaterialTheme.typography.titleMedium)
        val then = wakes.getOrNull(1)?.let { "then ${formatHumanTime(it.at, now, is24Hour = clock)} · " }.orEmpty()
        Text("$then${deck.listening} listening", style = MaterialTheme.typography.bodySmall.tabular)
        Text("${deck.active} active · ${deck.paused} paused", style = MaterialTheme.typography.bodySmall.tabular,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun tokenLabel(n: Long): String = when {
    n == 0L -> "—"
    n < 1000 -> n.toString()
    n < 999_500 -> "${(n / 1000.0).roundToLong()}k"
    else -> String.format(Locale.getDefault(), "%.1fM", n / 1_000_000.0)
}

@Composable
internal fun TokensCard(data: ActivitySnapshot, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val colors = data.topModels7d.mapIndexed { i, model ->
        when {
            model.label == "Other" -> scheme.outlineVariant
            i == 0 -> scheme.primary
            else -> scheme.secondary
        }
    }
    Bento("CHAT TOKENS · 7 d", modifier) {
        Text(tokenLabel(data.tokens7dTotal), style = MaterialTheme.typography.headlineSmall.tabular)
        val daily = data.dailyTokens7d
        val labels = daily.map { it.day.dayOfWeek.getDisplayName(TextStyle.NARROW, Locale.getDefault()) }
        Bars(daily.map { it.tokens }, colors, 36.dp, "Daily chat tokens, ${data.tokens7dTotal} total. " +
            daily.joinToString { "${it.day.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault())} ${it.tokens.sum()}" })
        Axis(labels, Modifier.padding(horizontal = 4.dp))
        data.topModels7d.forEachIndexed { i, share ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Canvas(Modifier.size(8.dp)) { drawCircle(colors[i]) }
                Text(share.label.substringAfterLast('/'), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall)
                Text("${share.percent}%", style = MaterialTheme.typography.labelSmall.tabular)
            }
        }
        data.cachePercent?.let { percent ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Cached", style = MaterialTheme.typography.labelSmall)
                Canvas(Modifier.weight(1f).height(4.dp).semantics {
                    contentDescription = "$percent percent of reported input cached"
                }) {
                    drawRect(scheme.surfaceContainerHighest)
                    drawRect(scheme.primary, size = Size(size.width * percent / 100, size.height))
                }
                Text("$percent%", style = MaterialTheme.typography.labelSmall.tabular)
            }
        }
    }
}

@Composable
internal fun RoutineCard(deck: Deck, now: Long, job: (String) -> Unit, routines: () -> Unit) {
    val merged = deck.busy || deck.lanes.isEmpty()
    Bento("ROUTINES · 24 h", open = if (merged) routines else null) {
        val counts = deck.routines.counts24h
        val summary = buildList {
            add("${counts.ok} ok")
            if (counts.failed > 0) add("${counts.failed} failed")
            if (counts.missed > 0) add("${counts.missed} missed")
        }.joinToString(" · ")
        Text(if (counts.total == 0) "No runs in 24 h" else summary, style = MaterialTheme.typography.titleSmall.tabular)
        if (merged) Timeline(horizon(deck, now), Modifier.fillMaxWidth())
        else for (plan in deck.lanes) {
            Row(Modifier.fillMaxWidth().clickable { job(plan.id) }.heightIn(min = TouchMin),
                verticalAlignment = Alignment.CenterVertically) {
                Text(plan.spec.name, Modifier.weight(1f).padding(end = 8.dp), maxLines = 2,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                Timeline(horizon(deck, now, plan.id), Modifier.weight(2f))
            }
        }
        Row {
            if (!merged) Spacer(Modifier.weight(1f))
            Axis(listOf("−12 h", "now", "+12 h"), Modifier.weight(2f))
        }
    }
}

@Composable
private fun Timeline(ticks: List<HorizonTick>, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val ordered = ticks.sortedBy { it.failed }
    val past = ticks.count { it.fraction <= .5f }
    val failed = ticks.count { it.failed }
    Canvas(modifier.height(24.dp).semantics {
        contentDescription = "Last 12 hours, $past runs, $failed failed or missed. Next 12 hours, ${ticks.size - past} wakes"
    }) {
        val mid = center.y
        val r = 4.dp.toPx()
        drawLine(scheme.outlineVariant, Offset(0f, mid), Offset(size.width, mid), 1.dp.toPx())
        drawLine(scheme.outline, Offset(center.x, 0f), Offset(center.x, size.height), 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(r, r / 2)))
        for (tick in ordered) {
            val x = size.width * tick.fraction
            if (tick.failed) {
                drawLine(scheme.error, Offset(x - r, mid - r), Offset(x + r, mid + r), r / 2)
                drawLine(scheme.error, Offset(x - r, mid + r), Offset(x + r, mid - r), r / 2)
            } else {
                val future = tick.fraction > .5f
                drawLine(if (future) scheme.outline else scheme.tertiary, Offset(x, mid - 1.5f * r),
                    Offset(x, mid + 1.5f * r), if (future) 1.dp.toPx() else 3.dp.toPx())
            }
        }
    }
}
