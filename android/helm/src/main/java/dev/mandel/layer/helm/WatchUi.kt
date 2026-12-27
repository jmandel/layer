@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.mandel.layer.helm

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import dev.mandel.layer.design.LayerIcons

@Composable
internal fun WatchSheet(
    agent: Agent, watch: LiveWatchView, dismiss: () -> Unit,
    onStop: () -> Unit = { agent.stopWatching(watch.chatId, watch.token) },
) {
    val status = watch.watchSegment()
    var expanded by remember(watch.token) { mutableStateOf(false) }
    val heading = if (status.deadline != null && !watch.on.screen && watch.on.notification == null &&
        watch.on.everySeconds != null) "Watching every ${watch.on.everySeconds} seconds" else status.full
    val trigger = buildList {
        if (watch.on.screen) add("Screen changes in ${watch.app}")
        watch.on.notification?.let { add("Notifications from ${it.packageName}") }
        watch.on.everySeconds?.let { add("Every $it seconds") }
    }.joinToString(" · ")
    ModalBottomSheet(dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Live watch", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                if (!status.ready) WatchCountdown(watch.deadline)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(painterResource(LayerIcons.Visibility), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                Text(heading, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
            }
            Text(watch.purpose)
            if (status.ready) {
                Text(if (watch.expired) "Screen closed. Update saved for this chat."
                    else "The update will be delivered to this chat after the current answer.")
            }
            WatchField("Checks completed", watch.checks.toString())
            WatchField("Trigger", trigger)
            if (!status.ready || watch.canPreview) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!status.ready) FilledTonalButton(
                    { agent.watches.checkNow(watch.token) }, enabled = watch.canCheck,
                ) { Text("Check now") }
                if (watch.canPreview) {
                    var viewing by remember(watch.token) { mutableStateOf(false) }
                    OutlinedButton({ viewing = true }) { Text("View screen") }
                    if (viewing) WatchPreviewDialog(agent, watch) { viewing = false }
                }
            }
            HorizontalDivider()
            DisclosureRow("Technical details", expanded, { expanded = !expanded })
            if (expanded) SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(watch.on.json().toString(2).orEmpty(), fontFamily = FontFamily.Monospace)
                    if (watch.resources.isNotEmpty()) Text(watch.resources.joinToString("\n"))
                    Text(watch.code, fontFamily = FontFamily.Monospace)
                }
            }
            HorizontalDivider()
            TextButton(onStop) {
                Text(if (status.ready) "Cancel pending update" else "Stop watching", color = MaterialTheme.colorScheme.error)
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
private fun WatchPreviewDialog(agent: Agent, watch: LiveWatchView, dismiss: () -> Unit) {
    val display = watch.display ?: return
    var retained by remember(watch.token) { mutableStateOf(false) }
    DisposableEffect(agent, watch.token) {
        val release = agent.watches.preview(watch.token)
        if (release == null) dismiss() else retained = true
        onDispose { release?.invoke() }
    }
    if (retained) Dialog(dismiss) {
        LiveScreen(display, watch.shape, Modifier.aspectRatio(watch.shape.width.toFloat() / watch.shape.height))
    }
}
