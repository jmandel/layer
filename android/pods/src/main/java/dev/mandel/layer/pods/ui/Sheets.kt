package dev.mandel.layer.pods.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AddToHomeScreen
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Downloading
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.DoNotDisturbOn
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.OfflineBolt
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.SyncProblem
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Surface
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.mandel.layer.pods.model.EpisodeDisplayPrefs
import dev.mandel.layer.pods.BuildConfig
import dev.mandel.layer.pods.model.AutoDeletePolicy
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.PredictiveCacheStatus
import dev.mandel.layer.pods.model.UserAgentMode
import dev.mandel.layer.pods.widget.PodsShortcuts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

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
fun EpisodeSheet(a: Actions, opened: Episode, fromShow: Boolean, predicted: Boolean = false) {
    val ctx = LocalContext.current
    // Live + seeded synchronously, so actions stay right if a download finishes while open (H6, M12).
    val live by remember(opened.mediaId) { a.c.observeEpisode(opened.feedId, opened.id) }
        .collectAsState(initial = remember(opened.mediaId) { a.c.peekEpisode(opened.feedId, opened.id) })
    val ep = live?.episode ?: opened
    val playback by a.c.playbackState.collectAsState()
    val home by a.c.homeState.collectAsState()
    val feed = live?.feed ?: home.feeds.firstOrNull { it.id == ep.feedId } ?: a.c.getFeedSnapshot(ep.feedId)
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
                        listOf(
                            feed?.title ?: ep.showTitle, Fmt.episodeMeta(ep, now),
                            when { ep.isAutoCached -> "Auto-cached"; ep.downloadState == DownloadState.DOWNLOADED -> "Downloaded"; else -> "" },
                        ).filter { it.isNotBlank() }.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            val summary = rememberSnippet(ep.summary)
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
                current && (playback.isPlaying || playback.isLoading) -> SheetItem(Icons.Rounded.Pause, "Pause") { done { a.togglePlayPause() } }
                ep.isInProgress -> SheetItem(Icons.Rounded.PlayArrow, "Resume", Fmt.left(ep)) { done { a.play(ep) } }
                else -> SheetItem(Icons.Rounded.PlayArrow, "Play", Fmt.words(ep.effectiveDurationMs).ifEmpty { null }) { done { a.play(ep) } }
            }
            if (ep.isAutoCached) SheetItem(Icons.Rounded.PushPin, "Keep download", "Smart Cache saved this; keep it so it's never removed") {
                done { a.pin(ep) }
            }
            when (ep.downloadState) {
                DownloadState.DOWNLOADED -> SheetItem(Icons.Rounded.Delete, if (ep.isAutoCached) "Remove from cache" else "Delete download", if (ep.fileSizeBytes > 0) Fmt.bytes(ep.fileSizeBytes) else null) {
                    done { a.deleteDownload(ep) }
                }
                DownloadState.DOWNLOADING, DownloadState.QUEUED -> SheetItem(Icons.Rounded.Close, "Cancel download") { done { a.cancelDownload(ep) } }
                DownloadState.FAILED -> SheetItem(Icons.Rounded.Refresh, "Retry download", if (ep.fileSizeBytes > 0) Fmt.bytes(ep.fileSizeBytes) else null) {
                    done { a.tick(); a.c.retryDownload(ep.feedId, ep.id) }
                }
                else -> SheetItem(Icons.Rounded.Download, "Download", if (ep.fileSizeBytes > 0) Fmt.bytes(ep.fileSizeBytes) else null) {
                    done { a.c.enqueueDownloads(pair); a.snack("Downloading…") }
                }
            }
            if (ep.played) SheetItem(Icons.Rounded.RadioButtonUnchecked, "Mark unplayed") { done { a.markPlayed(ep, false) } }
            else SheetItem(Icons.Rounded.CheckCircle, "Mark played") {
                done { a.markPlayed(ep, true) }
            }
            if (predicted) SheetItem(Icons.Rounded.DoNotDisturbOn, "Not now", "Hide it from For You; Pods learns from this") {
                done { a.c.dismissPrediction(ep.feedId, ep.id); a.snack("Hidden from For You") }
            }
            if (fromShow) SheetItem(Icons.Rounded.SelectAll, "Select") { done { a.vm.toggleSelect(ep.feedId, ep.id) } }
            else SheetItem(Icons.Rounded.Podcasts, "Go to ${feed?.title ?: "show"}") { done { a.openShow(ep.feedId) } }
            if (feed != null) SheetItem(Icons.Rounded.AddToHomeScreen, "Pin ${feed.title} to home screen", "One tap plays the latest episode") {
                done { if (!PodsShortcuts.requestPin(ctx, feed)) a.snack("This launcher can't pin shortcuts") }
            }
        }
    }
}

/**
 * The show page's one ⚙: "This show" (four per-show rows), then
 * "All shows · Episode display" (global, with a live preview row, and
 * the list behind updates as you toggle), then the show's own actions.
 * Episode display lives only here, next to the episodes it changes.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShowSettingsSheet(a: Actions, feedId: String) {
    val ctx = LocalContext.current
    val state by remember(feedId) { a.c.observeShow(feedId) }
        .collectAsState(initial = remember(feedId) { a.c.peekShow(feedId) })
    val s = state
    var confirmImmediateDelete by remember(feedId) { mutableStateOf(false) }
    val playedDownloads by produceState(0, feedId, s?.episodes) {
        value = withContext(Dispatchers.IO) { runCatching { a.c.countPlayedDownloads(feedId) }.getOrDefault(0) }
    }
    // A light scrim, so display changes are visible on the list behind the sheet.
    ModalBottomSheet(onDismissRequest = { a.dismiss() }, scrimColor = MaterialTheme.colorScheme.scrim.copy(alpha = 0.16f)) {
        if (s == null) { Spacer(Modifier.height(120.dp)); return@ModalBottomSheet }
        var prefs by remember(s.prefs) { mutableStateOf(s.prefs) }
        fun set(p: FeedPrefs) { prefs = p; a.c.updateFeedPrefs(p) }
        Column(Modifier.navigationBarsPadding().padding(bottom = 12.dp).verticalScroll(rememberScrollState())) {
            Row(Modifier.padding(horizontal = 24.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Artwork(s.feed.imageUrl, s.feed.title, Modifier.size(40.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(s.feed.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Fmt.cadenceLine(s.feed, autoRefresh = prefs.autoRefresh).takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            SectionLabel("This show")

            // 1. Check for new episodes (pause for offline / self-hosted / completed archive shows)
            SettingRow(
                "Check for new episodes",
                if (prefs.autoRefresh) "Automatically check this feed for new episodes"
                else "Paused · keeps local episodes without checking or showing errors",
                prefs.autoRefresh,
                { set(prefs.copy(autoRefresh = it)) },
            )
            // 2. Auto-download · keep N
            SettingRow("Download new episodes", if (prefs.autoDownload) "Keep the latest ${prefs.keepCount}" else "Stream until you download", prefs.autoDownload, { set(prefs.copy(autoDownload = it)) }) {
                if (prefs.autoDownload) Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { set(prefs.copy(keepCount = (prefs.keepCount - 1).coerceAtLeast(1))) }) { Icon(Icons.Rounded.Remove, "Keep fewer") }
                    Text("${prefs.keepCount}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    IconButton(onClick = { set(prefs.copy(keepCount = (prefs.keepCount + 1).coerceAtMost(50))) }) { Icon(Icons.Rounded.Add, "Keep more") }
                    Text("episodes", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            // 3. Auto-delete after playing
            Column(Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) {
                Text("Delete after playing", style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(6.dp))
                val opts = listOf(AutoDeletePolicy.IMMEDIATE to "Right away", AutoDeletePolicy.AFTER_24H to "After 24 h", AutoDeletePolicy.NEVER to "Never")
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    opts.forEachIndexed { i, (p, label) ->
                        SegmentedButton(
                            selected = prefs.autoDeletePolicy == p,
                            onClick = {
                                if (p == AutoDeletePolicy.IMMEDIATE && prefs.autoDeletePolicy != AutoDeletePolicy.IMMEDIATE && playedDownloads > 0) {
                                    confirmImmediateDelete = true
                                } else {
                                    set(prefs.copy(autoDeletePolicy = p))
                                }
                            },
                            shape = SegmentedButtonDefaults.itemShape(i, opts.size),
                        ) { Text(label, maxLines = 1) }
                    }
                }
            }
            // 4. Remove ads · fetch as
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
            // 5. Exact wake at release (only relevant when auto-refresh is enabled)
            if (prefs.autoRefresh) {
                SettingRow(
                    "Check right at release",
                    "Wake exactly when new episodes usually appear" + (Fmt.cadence(s.feed).takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""),
                    prefs.pinnedExactWake, { set(prefs.copy(pinnedExactWake = it)) },
                )
            }

            // 6. Per-show actions (kept together with "This show")
            SheetItem(Icons.Rounded.AddToHomeScreen, "Pin to home screen", "One tap plays the latest episode") {
                if (!PodsShortcuts.requestPin(ctx, s.feed)) a.snack("This launcher can't pin shortcuts")
                a.dismiss()
            }
            if (s.feed.archived) SheetItem(Icons.Rounded.Unarchive, "Unarchive") { a.c.setFeedArchived(feedId, false); a.dismiss() }
            else SheetItem(Icons.Rounded.Archive, "Archive", "Hide from the list; keeps syncing") {
                a.c.setFeedArchived(feedId, true)
                a.dismiss()
                if ((a.vm.top as? Screen.Show)?.feedId == feedId) a.vm.back()
                a.snack("Archived ${s.feed.title}", "Undo") { a.c.setFeedArchived(feedId, false) }
            }
            SheetItem(Icons.Rounded.Delete, "Unsubscribe", tint = MaterialTheme.colorScheme.error) {
                a.c.unsubscribeFeed(feedId)
                a.dismiss()
                if ((a.vm.top as? Screen.Show)?.feedId == feedId) a.vm.back()
                a.snack("Unsubscribed from ${s.feed.title}", "Undo") { a.c.restoreFeed(feedId) }
            }

            HorizontalDivider(Modifier.padding(top = 8.dp))
            SectionLabel("All shows", "Episode display")
            EpisodeDisplaySection(a, s.episodes.firstOrNull { !it.played } ?: s.episodes.firstOrNull(), s.feed.imageUrl, s.feed.title)
        }
        if (confirmImmediateDelete) {
            AlertDialog(
                onDismissRequest = { confirmImmediateDelete = false },
                title = { Text("Delete played downloads?") },
                text = { Text(Fmt.autoDeleteConfirmBody(playedDownloads)) },
                confirmButton = {
                    TextButton(onClick = {
                        confirmImmediateDelete = false
                        set(prefs.copy(autoDeletePolicy = AutoDeletePolicy.IMMEDIATE))
                    }) { Text("Delete & switch") }
                },
                dismissButton = { TextButton(onClick = { confirmImmediateDelete = false }) { Text("Cancel") } },
            )
        }
    }
}

@Composable
private fun SectionLabel(title: String, detail: String? = null) = Row(Modifier.padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 4.dp)) {
    Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    if (detail != null) Text(" · $detail", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/**
 * Global episode display: a preview row (the show's next unplayed episode),
 * description lines as one segmented row, and what the second line shows as
 * a wrap of chips. Every change applies at once, everywhere.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EpisodeDisplaySection(a: Actions, sample: Episode?, feedArt: String?, showTitle: String) {
    val d by a.c.episodeDisplayPrefs.collectAsState()
    val now = rememberMinute()
    fun set(p: EpisodeDisplayPrefs) { if (p != d) { a.tick(); a.c.setEpisodeDisplayPrefs(p) } }
    if (sample != null) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow, shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                .semantics { contentDescription = "Preview" },
        ) {
            EpisodeRow(
                a, sample, feedArt, showTitle, now, current = false, playing = false, display = d,
                selecting = false, selected = false, onSelect = null, fromShow = true, interactive = false,
                modifier = Modifier.padding(vertical = 4.dp),
            )
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp)) {
        Text("Description", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            for (n in 0..3) SegmentedButton(
                selected = d.descriptionLines.coerceIn(0, 3) == n, onClick = { set(d.copy(descriptionLines = n)) },
                shape = SegmentedButtonDefaults.itemShape(n, 4), icon = {},
            ) { Text(Fmt.descriptionLines(n), maxLines = 1, style = MaterialTheme.typography.labelMedium) }
        }
        Spacer(Modifier.height(12.dp))
        Text("Show on each episode", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val chips = listOf(
                Triple("Date", d.showDate) { v: Boolean -> d.copy(showDate = v) },
                Triple("Duration", d.showDuration) { v: Boolean -> d.copy(showDuration = v) },
                Triple("Episode art", d.showEpisodeArt) { v: Boolean -> d.copy(showEpisodeArt = v) },
                Triple("Episode #", d.showEpisodeNumber) { v: Boolean -> d.copy(showEpisodeNumber = v) },
                Triple("File size", d.showFileSize) { v: Boolean -> d.copy(showFileSize = v) },
                Triple("Ads removed", d.showAdCutCount) { v: Boolean -> d.copy(showAdCutCount = v) },
            )
            for ((label, on, toggle) in chips) FilterChip(
                selected = on, onClick = { set(toggle(!on)) }, label = { Text(label) },
                leadingIcon = if (on) ({ Icon(Icons.Rounded.Check, null, Modifier.size(FilterChipDefaults.IconSize)) }) else null,
            )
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

/**
 * App Settings sheet (opened from the Home top-row Settings button or For You's Smart Cache pill):
 * Feeds & Library first (Add feed by URL, Import OPML, Archived shows, Downloads while there are any), then Smart Cache
 * (Charging + Wi-Fi), then quiet Layer sync status (action only when access needed or errored).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppSettingsSheet(a: Actions, focusSmartCache: Boolean = false) {
    val home by a.c.homeState.collectAsState()
    val predictions by a.c.predictionsState.collectAsState()
    val now = rememberMinute()
    val scrollState = rememberScrollState()
    var smartCacheY by remember { mutableIntStateOf(0) }
    var scrolledToCache by remember(focusSmartCache) { mutableStateOf(false) }

    LaunchedEffect(focusSmartCache, smartCacheY) {
        if (focusSmartCache && !scrolledToCache && smartCacheY > 0) {
            scrolledToCache = true
            scrollState.scrollTo(smartCacheY)
        }
    }

    ModalBottomSheet(onDismissRequest = { a.dismiss() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.navigationBarsPadding().padding(bottom = 12.dp).verticalScroll(scrollState)) {
            Text("Settings", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp))

            // 1. Feeds & Library
            Text(
                "Feeds & library",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 2.dp),
            )
            SheetItem(Icons.Rounded.Link, "Add feed by URL", "Paste an RSS or podcast feed address") {
                a.vm.overlay = Overlay.AddByUrl
            }
            SheetItem(Icons.Rounded.FileOpen, "Import OPML", "Import shows from another podcast app") {
                a.dismiss()
                a.act.startOpmlImport()
            }
            SheetItem(
                Icons.Rounded.Archive,
                "Archived shows",
                if (home.archivedCount > 0) "${Fmt.count(home.archivedCount)} archived" else "None archived",
            ) {
                a.dismiss()
                a.vm.open(Screen.Archived)
            }
            DownloadsItem(a)

            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            // 2. Smart Cache (Charging + Wi-Fi)
            Column(Modifier.onGloballyPositioned { smartCacheY = it.positionInParent().y.toInt() }) {
                SmartCacheSection(a, predictions.cacheStatus)
            }

            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            // 3. Quiet Layer sync status (action ONLY when access isn't granted or sync errored/stale)
            LayerSyncStatusRow(a, home.sync, now)

            Row(
                Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Version ${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (home.sync.available) {
                    TextButton(onClick = { a.dismiss(); a.act.openTrash() }) {
                        Text("Trash")
                    }
                }
            }
        }
    }
}

/** Downloads, only while there are some; its own subscription, so progress ticks redraw this row alone. */
@Composable
private fun DownloadsItem(a: Actions) {
    val s by a.c.downloadsState.collectAsState()
    if (!s.hasActivity) return
    val onlyFailed = s.activeAndQueuedCount == 0
    SheetItem(if (onlyFailed) Icons.Rounded.ErrorOutline else Icons.Rounded.Downloading, "Downloads", Fmt.downloadStripText(s)) {
        a.vm.overlay = Overlay.Downloads
    }
}

@Composable
private fun LayerSyncStatusRow(a: Actions, sync: dev.mandel.layer.pods.model.LayerSyncState, now: Long) {
    val st = Fmt.layerSyncStatus(sync, now)
    val icon = when {
        !sync.available -> Icons.Rounded.CloudOff
        !sync.granted -> Icons.Rounded.Sync
        st.isError -> Icons.Rounded.SyncProblem
        sync.stale -> Icons.Rounded.CloudOff
        else -> Icons.Rounded.CloudDone
    }
    val tint = when {
        st.isError -> MaterialTheme.colorScheme.error
        sync.granted && !sync.stale -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = tint)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(st.title, style = MaterialTheme.typography.bodyLarge)
            Text(
                st.detail,
                style = MaterialTheme.typography.bodySmall,
                color = if (st.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        st.action?.let { actionLabel ->
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = {
                a.tick()
                a.dismiss()
                if (!sync.granted) a.act.requestLayer()
                else a.c.triggerLayerSync()
            }) {
                Text(actionLabel)
            }
        }
    }
}

private const val GIB = 1024L * 1024L * 1024L
private val BUDGETS = listOf(1L, 2L, 5L, 10L, 20L).map { it * GIB }

/**
 * Smart Cache (Wi-Fi + charging): on/off, how full it is against the budget,
 * a reminder that your own downloads are separate, budget chips, and the
 * last run with Optimize now / Clear cache (inline status so feedback is never
 * hidden behind the sheet scrim, M2).
 */
@Composable
private fun SmartCacheSection(a: Actions, s: PredictiveCacheStatus) {
    val now = rememberMinute()
    var inlineStatus by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(inlineStatus) {
        if (inlineStatus != null) {
            delay(4_000L)
            inlineStatus = null
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp)) {
        Row(
            Modifier.fillMaxWidth().clickable { a.c.setPredictiveCacheEnabled(!s.enabled) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.OfflineBolt, null, tint = if (s.enabled) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text("Smart Cache", style = MaterialTheme.typography.bodyLarge)
                Text(
                    "Keeps what you'll likely play next ready offline · on Wi-Fi while charging",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = s.enabled, onCheckedChange = { a.c.setPredictiveCacheEnabled(it) })
        }
        Column(Modifier.padding(start = 40.dp).alpha(if (s.enabled) 1f else 0.55f)) {
            Spacer(Modifier.height(12.dp))
            StorageBar(s.usageFraction)
            Spacer(Modifier.height(6.dp))
            Text(Fmt.cacheCaption(s), style = MaterialTheme.typography.bodyMedium)
            Text(Fmt.manualCaption(s), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
            Text("Budget", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(4.dp))
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                BUDGETS.forEachIndexed { i, b ->
                    SegmentedButton(
                        selected = s.budgetBytes == b, onClick = { a.tick(); a.c.setPredictiveCacheBudgetBytes(b) },
                        shape = SegmentedButtonDefaults.itemShape(i, BUDGETS.size), icon = {},
                    ) { Text(Fmt.budget(b), maxLines = 1, style = MaterialTheme.typography.labelMedium) }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                Fmt.lastOptimized(s, now), style = MaterialTheme.typography.bodySmall,
                color = if (s.lastError != null && !s.isRunning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledTonalButton(enabled = s.enabled && !s.isRunning, onClick = {
                    a.tick(); a.c.runPredictiveCacheNow(); inlineStatus = "Optimizing Smart Cache…"
                }) { Text(if (s.isRunning) "Optimizing…" else "Optimize now") }
                Spacer(Modifier.width(8.dp))
                TextButton(enabled = s.cachedCount > 0 || s.usedBytes > 0, onClick = {
                    a.tick(); a.c.clearPredictiveCache(); inlineStatus = "Cleared Smart Cache · your downloads were kept"
                }) { Text("Clear cache") }
            }
            AnimatedVisibility(visible = inlineStatus != null) {
                inlineStatus?.let { msg ->
                    Text(
                        msg, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }
    }
}

/** used / budget as a rounded 8 dp bar. */
@Composable
private fun StorageBar(fraction: Float) {
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    val fill = MaterialTheme.colorScheme.tertiary
    val shownState = animateFloatAsState(fraction.coerceIn(0f, 1f), tween(300), label = "storage")
    Canvas(Modifier.fillMaxWidth().height(8.dp)) {
        val r = CornerRadius(size.height / 2)
        drawRoundRect(track, cornerRadius = r)
        val shown = shownState.value
        if (shown > 0f) drawRoundRect(fill, size = Size((size.width * shown).coerceAtLeast(size.height), size.height), cornerRadius = r)
    }
}

@Composable
fun AddByUrlDialog(a: Actions) {
    var url by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    fun submit() {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return
        val u = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
        a.dismiss()
        a.act.subscribe(u)
    }
    AlertDialog(
        onDismissRequest = { a.dismiss() },
        title = { Text("Add a show") },
        text = {
            OutlinedTextField(
                url, { url = it }, label = { Text("Feed address") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrect = false, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
            )
        },
        confirmButton = {
            TextButton(enabled = url.isNotBlank(), onClick = { submit() }) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = { a.dismiss() }) { Text("Cancel") } },
    )
}
