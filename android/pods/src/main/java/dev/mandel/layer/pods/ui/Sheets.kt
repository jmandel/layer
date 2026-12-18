package dev.mandel.layer.pods.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.filled.PlaylistRemove
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddToHomeScreen
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.text.HtmlCompat
import dev.mandel.layer.pods.BuildConfig
import dev.mandel.layer.pods.model.AutoDeletePolicy
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.UserAgentMode
import dev.mandel.layer.pods.widget.PodsShortcuts

@Composable
private fun SheetItem(icon: ImageVector, title: String, detail: String? = null, tint: Color = Color.Unspecified, onClick: () -> Unit) = ListItem(
    headlineContent = { Text(title, color = tint) },
    supportingContent = detail?.let { { Text(it) } },
    leadingContent = { Icon(icon, null, tint = if (tint == Color.Unspecified) MaterialTheme.colorScheme.onSurfaceVariant else tint) },
    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    modifier = Modifier.clickable(onClick = onClick),
)

/** Long-press on any episode. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EpisodeSheet(a: Actions, ep: Episode, fromShow: Boolean) {
    val ctx = LocalContext.current
    val playback by a.c.playbackState.collectAsState()
    val home by a.c.homeState.collectAsState()
    val feed = home.feeds.firstOrNull { it.id == ep.feedId } ?: a.c.getFeedSnapshot(ep.feedId)
    val current = playback.episode?.let { it.id == ep.id && it.feedId == ep.feedId } == true
    val now = rememberMinute()
    val pair = listOf(ep.feedId to ep.id)
    fun done(f: () -> Unit) { f(); a.dismiss() }

    ModalBottomSheet(onDismissRequest = { a.dismiss() }) {
        Column(Modifier.navigationBarsPadding().padding(bottom = 12.dp).verticalScroll(rememberScrollState())) {
            Row(Modifier.padding(horizontal = 24.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Artwork(ep.imageUrl, feed?.title ?: ep.showTitle, Modifier.size(48.dp), fallbackUrl = feed?.imageUrl)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(ep.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        listOf(feed?.title ?: ep.showTitle, Fmt.episodeMeta(ep, now)).filter { it.isNotBlank() }.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            val summary = remember(ep.summary) { HtmlCompat.fromHtml(ep.summary, HtmlCompat.FROM_HTML_MODE_COMPACT).toString().trim() }
            if (summary.isNotEmpty()) {
                var expanded by remember { mutableStateOf(false) }
                Text(
                    summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable { expanded = !expanded }.padding(horizontal = 24.dp, vertical = 8.dp),
                )
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            when {
                current && playback.isPlaying -> SheetItem(Icons.Filled.Pause, "Pause") { done { a.c.togglePlayPause() } }
                ep.isInProgress -> SheetItem(Icons.Filled.PlayArrow, "Resume", Fmt.left(ep)) { done { a.play(ep) } }
                else -> SheetItem(Icons.Filled.PlayArrow, "Play", Fmt.words(ep.effectiveDurationMs).ifEmpty { null }) { done { a.play(ep) } }
            }
            if (!current) SheetItem(Icons.AutoMirrored.Filled.PlaylistPlay, "Play next") {
                done { a.c.addToQueue(pair, playNext = true); a.snack("Playing next") }
            }
            if (ep.inQueue) SheetItem(Icons.Filled.PlaylistRemove, "Remove from Up Next") { done { a.c.removeFromQueue(ep.feedId, ep.id) } }
            else SheetItem(Icons.AutoMirrored.Filled.PlaylistAdd, "Add to Up Next") { done { a.c.addToQueue(pair); a.snack("Added to Up Next") } }
            when (ep.downloadState) {
                DownloadState.DOWNLOADED -> SheetItem(Icons.Filled.Delete, "Delete download", if (ep.fileSizeBytes > 0) Fmt.bytes(ep.fileSizeBytes) else null) {
                    done { a.c.deleteDownloads(pair) }
                }
                DownloadState.DOWNLOADING, DownloadState.QUEUED -> SheetItem(Icons.Filled.Delete, "Cancel download") { done { a.c.deleteDownloads(pair) } }
                else -> SheetItem(Icons.Filled.Download, "Download", if (ep.fileSizeBytes > 0) Fmt.bytes(ep.fileSizeBytes) else null) {
                    done { a.c.enqueueDownloads(pair) }
                }
            }
            if (ep.played) SheetItem(Icons.Filled.RadioButtonUnchecked, "Mark unplayed") { done { a.c.markPlayed(pair, false) } }
            else SheetItem(Icons.Filled.CheckCircle, "Mark played") {
                done { a.c.markPlayed(pair, true); a.snack("Marked played", "Undo") { a.c.markPlayed(pair, false) } }
            }
            if (fromShow) SheetItem(Icons.Filled.SelectAll, "Select") { done { a.vm.toggleSelect(ep.feedId, ep.id) } }
            else SheetItem(Icons.Filled.Podcasts, "Go to ${feed?.title ?: "show"}") { done { a.openShow(ep.feedId) } }
            if (feed != null) SheetItem(Icons.Filled.AddToHomeScreen, "Pin ${feed.title} to home screen", "One tap plays the latest episode") {
                done { if (!PodsShortcuts.requestPin(ctx, feed)) a.snack("This launcher can't pin shortcuts") }
            }
        }
    }
}

/** Per-show settings: four rows, then the show's own actions. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShowSettingsSheet(a: Actions, feedId: String) {
    val ctx = LocalContext.current
    val state by remember(feedId) { a.c.observeShow(feedId) }.collectAsState(null)
    val s = state
    ModalBottomSheet(onDismissRequest = { a.dismiss() }) {
        if (s == null) { Spacer(Modifier.height(120.dp)); return@ModalBottomSheet }
        var prefs by remember(s.prefs) { mutableStateOf(s.prefs) }
        fun set(p: FeedPrefs) { prefs = p; a.c.updateFeedPrefs(p) }
        Column(Modifier.navigationBarsPadding().padding(bottom = 12.dp).verticalScroll(rememberScrollState())) {
            Row(Modifier.padding(horizontal = 24.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Artwork(s.feed.imageUrl, s.feed.title, Modifier.size(40.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(s.feed.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Fmt.cadenceLine(s.feed).takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))

            // 1. Auto-download · keep N
            SettingRow("Download new episodes", if (prefs.autoDownload) "Keep the latest ${prefs.keepCount}" else "Stream until you download", prefs.autoDownload, { set(prefs.copy(autoDownload = it)) }) {
                if (prefs.autoDownload) Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { set(prefs.copy(keepCount = (prefs.keepCount - 1).coerceAtLeast(1))) }) { Icon(Icons.Filled.Remove, "Keep fewer") }
                    Text("${prefs.keepCount}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    IconButton(onClick = { set(prefs.copy(keepCount = (prefs.keepCount + 1).coerceAtMost(50))) }) { Icon(Icons.Filled.Add, "Keep more") }
                    Text("episodes", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            // 2. Auto-delete after playing
            Column(Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) {
                Text("Delete after playing", style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(6.dp))
                val opts = listOf(AutoDeletePolicy.IMMEDIATE to "Right away", AutoDeletePolicy.AFTER_24H to "After 24 h", AutoDeletePolicy.NEVER to "Never")
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    opts.forEachIndexed { i, (p, label) ->
                        SegmentedButton(
                            selected = prefs.autoDeletePolicy == p, onClick = { set(prefs.copy(autoDeletePolicy = p)) },
                            shape = SegmentedButtonDefaults.itemShape(i, opts.size),
                        ) { Text(label, maxLines = 1) }
                    }
                }
            }
            // 3. Remove ads · fetch as
            SettingRow("Remove ads", if (prefs.removeAds) "Cut inserted ads while playing; nothing is deleted" else "Play the episode as published", prefs.removeAds, { set(prefs.copy(removeAds = it)) }) {
                Column {
                    Text("Fetch as", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    val modes = UserAgentMode.entries
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        modes.forEachIndexed { i, m ->
                            SegmentedButton(
                                selected = prefs.userAgent == m, onClick = { set(prefs.copy(userAgent = m)) },
                                shape = SegmentedButtonDefaults.itemShape(i, modes.size),
                                icon = {},
                            ) { Text(if (m == UserAgentMode.ANTENNAPOD) "AP" else m.label, maxLines = 1, style = MaterialTheme.typography.labelMedium) }
                        }
                    }
                }
            }
            // 4. Exact wake at release
            SettingRow(
                "Check right at release",
                "Wake exactly when new episodes usually appear" + (Fmt.cadence(s.feed).takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""),
                prefs.pinnedExactWake, { set(prefs.copy(pinnedExactWake = it)) },
            )

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SheetItem(Icons.Filled.Refresh, "Check for new episodes") { a.c.refreshFeed(feedId); a.dismiss() }
            SheetItem(Icons.Filled.AddToHomeScreen, "Pin to home screen", "One tap plays the latest episode") {
                if (!PodsShortcuts.requestPin(ctx, s.feed)) a.snack("This launcher can't pin shortcuts")
                a.dismiss()
            }
            if (s.feed.archived) SheetItem(Icons.Filled.Unarchive, "Unarchive") { a.c.setFeedArchived(feedId, false); a.dismiss() }
            else SheetItem(Icons.Filled.Archive, "Archive", "Hide from the list; keeps syncing") {
                a.c.setFeedArchived(feedId, true)
                a.dismiss()
                a.vm.back()
                a.snack("Archived ${s.feed.title}", "Undo") { a.c.setFeedArchived(feedId, false) }
            }
            SheetItem(Icons.Filled.Delete, "Unsubscribe", tint = MaterialTheme.colorScheme.error) {
                a.c.unsubscribeFeed(feedId)
                a.dismiss()
                if ((a.vm.top as? Screen.Show)?.feedId == feedId) a.vm.back()
                a.snack("Unsubscribed from ${s.feed.title}", "Undo") { a.c.restoreFeed(feedId) }
            }
        }
    }
}

@Composable
private fun SettingRow(
    title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit,
    extra: (@Composable () -> Unit)? = null,
) = Column(Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(horizontal = 24.dp, vertical = 8.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
    if (extra != null && checked) { Spacer(Modifier.height(4.dp)); extra() }
}

/** Footer → Settings: adding shows and Layer. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppSettingsSheet(a: Actions) {
    val home by a.c.homeState.collectAsState()
    ModalBottomSheet(onDismissRequest = { a.dismiss() }) {
        Column(Modifier.navigationBarsPadding().padding(bottom = 12.dp)) {
            Text("Pods", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp))
            SheetItem(Icons.Filled.Link, "Add a show", "Paste its feed address") { a.vm.overlay = Overlay.AddByUrl }
            SheetItem(Icons.Filled.FileOpen, "Import OPML", "From AntennaPod, Pocket Casts, Overcast…") { a.dismiss(); a.act.startOpmlImport() }
            SheetItem(
                Icons.Filled.Sync, "Sync with AntennaPod",
                when {
                    !home.sync.available -> "Needs the Layer app"
                    home.sync.granted -> "On" + if (home.sync.lastOkAt > 0) " · synced " + Fmt.ago(home.sync.lastOkAt, System.currentTimeMillis()) + " ago" else ""
                    else -> "Share shows, positions and queue through Layer"
                },
            ) { a.dismiss(); if (home.sync.granted) a.c.triggerLayerSync() else a.act.requestLayer() }
            SheetItem(Icons.Filled.Refresh, "Check all shows now") { a.dismiss(); a.c.refreshAll(expedited = true) }
            Text(
                "Version ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
fun AddByUrlDialog(a: Actions) {
    var url by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { a.dismiss() },
        title = { Text("Add a show") },
        text = {
            OutlinedTextField(
                url, { url = it }, label = { Text("Feed address") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrect = false),
                modifier = Modifier.imePadding(),
            )
        },
        confirmButton = {
            TextButton(enabled = url.isNotBlank(), onClick = {
                val u = url.trim().let { if (it.startsWith("http")) it else "https://$it" }
                a.dismiss()
                a.act.subscribe(u)
            }) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = { a.dismiss() }) { Text("Cancel") } },
    )
}
