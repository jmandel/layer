@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.mandel.layer.helm

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog

@Composable
internal fun WatchSheet(
    agent: Agent, watches: List<WatchView>, dismiss: () -> Unit,
    onStop: (WatchView) -> Unit = { agent.stopWatching(it.chatId, it.id) },
    /** Null when it's opened from within the chat. */
    onOpenChat: ((String) -> Unit)? = null,
) {
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            kotlinx.coroutines.delay(1000)
            value = System.currentTimeMillis()
        }
    }
    val clock = android.text.format.DateFormat.is24HourFormat(androidx.compose.ui.platform.LocalContext.current)
    ModalBottomSheet(dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val visible = watches.filter { it.on != WatchTrigger.TaskExit }
            Text(if (onOpenChat != null && visible.size == 1) "Watch" else "Watching · ${visible.size}", style = MaterialTheme.typography.titleLarge)
            for (watch in visible) key(watch.id) {
                HorizontalDivider()
                val dormant = watch.waiting(now)
                val window = watch.watchWindow(now, clock)
                val trigger = when (val on = watch.on) {
                    is WatchTrigger.Poll -> if (dormant) "Checks every ${on.seconds}s (coasts ~15m)" else watch.liveUntil?.let {
                        "Every ${on.seconds}s · Live for ${((it - now + 59999) / 60000).coerceAtLeast(0)} more min"
                    } ?: "Coasting · About every 15 minutes"
                    is WatchTrigger.Notification -> "Notifications from ${on.filter.packageName}"
                    is WatchTrigger.Timer -> "Check back at ${formatHumanTime(watch.due ?: on.due, now, is24Hour = clock)}"
                    is WatchTrigger.Cdp -> "Browser events in ${on.tabName}"
                    WatchTrigger.Screen -> "Screen changes in ${watch.app}"
                    WatchTrigger.TaskExit -> ""
                }
                Text(watch.purpose, style = MaterialTheme.typography.titleMedium)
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
                    if (watch.on == WatchTrigger.Screen) WatchField("Checks completed", watch.checks.toString())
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
                    if (onOpenChat != null) OutlinedButton({ onOpenChat(watch.chatId) }) { Text("Open chat") }
                    TextButton({ onStop(watch) }) { Text(watch.stopLabel, color = MaterialTheme.colorScheme.error) }
                }
                var expanded by remember { mutableStateOf(false) }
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
                        Text(watch.code, fontFamily = FontFamily.Monospace)
                    }
                }
            }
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
