@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.mandel.layer.helm

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog

/** One watch by itself, from Home's Routines or the Deck. */
@Composable
internal fun WatchPane(
    agent: Agent, dest: ActiveDest.Watch, gutter: Dp, modifier: Modifier, back: () -> Unit, openChat: (String) -> Unit,
) {
    val views by agent.watchViews.collectAsState()
    val loaded by agent.watches.loaded.collectAsState()
    val watch = views[dest.chatId]?.find { it.id == dest.id && it.on != WatchTrigger.TaskExit }
    // One that ends while it's being looked at keeps its name.
    var purpose by rememberSaveable { mutableStateOf("") }
    if (watch != null) SideEffect { purpose = watch.purpose }
    val scroll = rememberScrollState()
    Column(modifier.navigationBarsPadding()) {
        DetailBar(watch?.purpose ?: purpose.ifEmpty { "Watch" }, gutter,
            if (watch != null) null else if (loaded) "No longer available" else "Loading…", back,
            actions = listOf("Open chat" to { openChat(dest.chatId) }), scrolled = { scroll.canScrollBackward })
        if (watch != null) Column(Modifier.watchColumn(scroll, gutter), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            WatchDetails(agent, watch, rememberWatchClock()) {
                back()
                agent.stopWatching(watch.chatId, watch.id)
            }
        }
    }
}

/** All that a chat watches, beside it. */
@Composable
internal fun WatchesPane(agent: Agent, detail: ChatDetail.Watches, gutter: Dp, modifier: Modifier, back: () -> Unit) {
    val views by agent.watchViews.collectAsState()
    val loaded by agent.watches.loaded.collectAsState()
    val watches = views[detail.sourceChatId].orEmpty().filter { it.on != WatchTrigger.TaskExit }
    val scroll = rememberScrollState()
    Column(modifier.navigationBarsPadding()) {
        DetailBar("Watching", gutter, when {
            watches.isNotEmpty() -> pluralize(watches.size, "watch", "watches")
            loaded -> "Nothing watched now"
            else -> "Loading…"
        }, back, scrolled = { scroll.canScrollBackward })
        WatchList(agent, watches, Modifier.watchColumn(scroll, gutter))
    }
}

private fun Modifier.watchColumn(scroll: ScrollState, gutter: Dp) =
    fillMaxWidth().verticalScroll(scroll).padding(start = gutter, top = 8.dp, end = gutter, bottom = 24.dp)

@Composable
internal fun WatchList(
    agent: Agent, watches: List<WatchView>, modifier: Modifier = Modifier,
    onStop: (WatchView) -> Unit = { agent.stopWatching(it.chatId, it.id) },
) {
    val now = rememberWatchClock()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        watches.forEachIndexed { i, watch ->
            key(watch.id) {
                if (i > 0) HorizontalDivider()
                Text(watch.purpose, style = MaterialTheme.typography.titleMedium)
                WatchDetails(agent, watch, now) { onStop(watch) }
            }
        }
    }
}

@Composable
private fun rememberWatchClock(): Long {
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            kotlinx.coroutines.delay(1000)
            value = System.currentTimeMillis()
        }
    }
    return now
}

/** How [watch] stands and what can be done about it, under its purpose. */
@Composable
internal fun ColumnScope.WatchDetails(agent: Agent, watch: WatchView, now: Long, onStop: () -> Unit) {
    val clock = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    val dormant = watch.waiting(now)
    val window = watch.watchWindow(now, clock)
    val trigger = when (val on = watch.on) {
        is WatchTrigger.Poll -> if (dormant) "Checks every ${on.seconds}s (coasts ~15m)" else watch.liveUntil?.let {
            "Every ${on.seconds}s · Live for ${((it - now + 59999) / 60000).coerceAtLeast(0)} more min"
        } ?: "Coasting · About every 15 minutes"
        is WatchTrigger.Notification -> "Notifications from ${on.filter.packageName}"
        is WatchTrigger.Timer -> "Check back at ${formatHumanTime(watch.due ?: on.due, now, is24Hour = clock)}"
        is WatchTrigger.Cdp -> "Browser events in ${on.tabName}"
        is WatchTrigger.Screen -> "Screen changes in ${watch.app}"
        WatchTrigger.TaskExit -> ""
    }
    Text(if (watch.renewable) "Watch expired" else window.takeIf { dormant } ?: trigger,
        Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.primary)
    if (dormant) Text(trigger)
    else if (window != null) Text(window, style = MaterialTheme.typography.titleSmall.tabular)
    if (watch.pending > 0) Text(if (watch.expired) "Screen closed. Update saved for this chat."
        else "Update ready · ${watch.pending} pending")
    if (watch.on is WatchTrigger.Cdp) {
        if (watch.status == WatchStatus.Watching) Text("Waiting for a matching event · ${watch.timeLeft(now)}")
    } else if (watch.on !is WatchTrigger.Timer && !dormant) {
        fun age(at: Long): String {
            val seconds = ((now - at) / 1000).coerceAtLeast(0)
            return if (seconds < 60) "${seconds}s ago" else "${seconds / 60}m ago"
        }
        if (watch.on is WatchTrigger.Screen) WatchField("Checks completed", watch.checks.toString())
        else {
            Text((watch.lastChecked?.let { "Checked ${age(it)}" } ?: "No checks yet") +
                " · " + (watch.lastMatched?.let { "Last match ${age(it)}" } ?: "No matches yet"))
            Text("${watch.wakes} of 30 wakes this hour")
            if (watch.liveUntil != null) Text("Then about every 15 minutes")
            if (watch.powerLimited) Text("Live polling paused while the phone is unplugged and asleep.")
            if (watch.failures > 0) Text("Consecutive failures · ${watch.failures}")
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (watch.renewable) FilledTonalButton({ agent.watches.renew(watch.id) }) { Text("Renew") }
        if (watch.checkableAt(now))
            FilledTonalButton({ agent.watches.checkNow(watch.id) }, enabled = watch.canCheckAt(now)) { Text("Check now") }
        if (watch.canAccelerateAt(now)) OutlinedButton({ agent.watches.goLive(watch.id) }) { Text("Go live") }
        if (watch.canPreview) {
            var viewing by remember { mutableStateOf(false) }
            OutlinedButton({ viewing = true }) { Text("View screen") }
            if (viewing) WatchPreviewDialog(agent, watch) { viewing = false }
        }
        TextButton(onStop) { Text(watch.stopLabel, color = MaterialTheme.colorScheme.error) }
    }
    var expanded by rememberSaveable(watch.id) { mutableStateOf(false) }
    DisclosureRow("Technical details", expanded, { expanded = !expanded })
    if (expanded) SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(trigger)
            watch.from?.let { Text((if (now < it) "Starts " else "Started ") + windowTime(it, now, clock)) }
            Text(watch.until?.let { (if (now < it) "Ends " else "Ended ") + windowTime(it, now, clock) }
                ?: "Expires ${formatHumanTime(watch.expiresAt, now, is24Hour = clock)}")
            watch.on.notification?.let { Text(it.json().toString(2).orEmpty()) }
            (watch.on as? WatchTrigger.Cdp)?.let { Text(it.json().toString(2).orEmpty()) }
            if (watch.resources.isNotEmpty()) Text(watch.resources.joinToString("\n"))
            if (watch.code.isNotBlank()) Text(watch.code, fontFamily = FontFamily.Monospace)
            else if (watch.on is WatchTrigger.Screen) Text("Wake on screen change")
        }
    }
}

@Composable
private fun WatchField(name: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyMedium.tabular)
    }
}

@Composable
private fun WatchPreviewDialog(agent: Agent, watch: WatchView, dismiss: () -> Unit) {
    val display = watch.display ?: return
    var retained by remember(watch.id) { mutableStateOf(false) }
    DisposableEffect(agent, watch.id) {
        val release = agent.watches.preview(watch.id)
        if (release == null) dismiss() else retained = true
        onDispose { release?.invoke() }
    }
    if (retained) Dialog(dismiss) {
        LiveScreen(display, watch.shape, Modifier.aspectRatio(watch.shape.width.toFloat() / watch.shape.height))
    }
}
