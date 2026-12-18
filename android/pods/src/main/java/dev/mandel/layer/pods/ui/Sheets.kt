package dev.mandel.layer.pods.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.material.icons.rounded.ChevronRight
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
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.OfflineBolt
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.SyncProblem
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.RadioButton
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
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import dev.mandel.layer.pods.model.EpisodeDisplayPrefs
import dev.mandel.layer.pods.model.PlayedDownloadsStats
import dev.mandel.layer.pods.model.ShowDefaults
import dev.mandel.layer.pods.model.ShowDetailState
import dev.mandel.layer.pods.BuildConfig
import dev.mandel.layer.pods.model.AutoDeletePolicy
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.LayerSyncMode
import dev.mandel.layer.pods.model.LibraryExportFormat
import dev.mandel.layer.pods.model.LibraryExportOptions
import dev.mandel.layer.pods.model.LibraryExportStats
import dev.mandel.layer.pods.model.PredictiveCacheStatus
import dev.mandel.layer.pods.model.UserAgentMode
import dev.mandel.layer.pods.widget.PodsShortcuts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
private fun SheetItem(
    icon: ImageVector, title: String, detail: String? = null, tint: Color = Color.Unspecified,
    /** It opens another page of the same sheet. */
    chevron: Boolean = false,
    onClick: () -> Unit,
) = ListItem(
    headlineContent = { Text(title, color = tint) },
    supportingContent = detail?.let { { Text(it) } },
    leadingContent = { Icon(icon, null, tint = if (tint == Color.Unspecified) MaterialTheme.colorScheme.onSurfaceVariant else tint) },
    trailingContent = if (chevron) ({ Icon(Icons.Rounded.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) }) else null,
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
 * The one sheet every settings page is drawn in, so going deeper or back swaps
 * its content and never closes and reopens it. Back (gesture, button or ←)
 * goes up one page; from the first page it closes the sheet. The scrim and
 * swiping down always close it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(a: Actions, page: Overlay.SettingsPage) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    // A page underneath keeps its scroll position and what's expanded.
    val saved = rememberSaveableStateHolder()
    fun back() {
        if (a.vm.overlayStack.size > 1) {
            a.backOverlay()
            saved.removeState(page.toString()) // opened again, it starts at its top
        } else {
            scope.launch { sheet.hide() }.invokeOnCompletion { if (!sheet.isVisible) a.dismiss() }
        }
    }
    ModalBottomSheet(
        onDismissRequest = { a.dismiss() },
        sheetState = sheet,
        // A light scrim, so display changes are visible on the list behind the sheet.
        scrimColor = MaterialTheme.colorScheme.scrim.copy(alpha = 0.16f),
        // The sheet's own Back closes every page at once and may get the gesture first, so Back is all ours.
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = false),
    ) {
        BackHandler { back() }
        saved.SaveableStateProvider(page.toString()) {
            Column(Modifier.fillMaxWidth()) {
                when (page) {
                    is Overlay.ShowSettings -> ShowSettingsPage(a, page.feedId)
                    is Overlay.AppSettings -> AppSettingsPage(a, page.focusSmartCache)
                    is Overlay.GlobalDefaults -> GlobalDefaultsPage(a, page.fromFeedId, ::back)
                    Overlay.ExportLibrary -> ExportLibraryPage(a, ::back)
                }
            }
        }
    }
}

/** ← and the title of a page opened from another one. */
@Composable
private fun PageHeader(title: String, onBack: () -> Unit) = Row(
    Modifier.fillMaxWidth().padding(start = 12.dp, end = 24.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically,
) {
    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
    Spacer(Modifier.width(4.dp))
    Text(title, style = MaterialTheme.typography.titleLarge)
}

/** The show, live and already there on the first frame. */
@Composable
private fun rememberShow(a: Actions, feedId: String): ShowDetailState? {
    val state by remember(feedId) { a.c.observeShow(feedId) }
        .collectAsState(initial = remember(feedId) { a.c.peekShow(feedId) })
    return state
}

/**
 * One show: the five settings it can take from the defaults or set for itself
 * (custom ones carry a rail and a reset), its own actions, then the way to the
 * defaults themselves.
 */
@Composable
private fun ShowSettingsPage(a: Actions, feedId: String) {
    val s = rememberShow(a, feedId)
    val defaults by a.c.showDefaults.collectAsState()
    if (s == null) { Spacer(Modifier.height(120.dp)); return }
    var prefs by remember(s.prefs) { mutableStateOf(s.prefs) }
    Row(Modifier.padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Artwork(s.feed.imageUrl, s.feed.title, Modifier.size(40.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(s.feed.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Fmt.cadenceLine(s.feed, autoRefresh = prefs.resolve(defaults).autoRefresh).takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 12.dp)) {
        ThisShowContent(a, s, prefs, defaults) { p ->
            if (p != prefs) { a.tick(); prefs = p; a.c.updateFeedPrefs(p) }
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        SheetItem(Icons.Rounded.Layers, "Defaults for all shows", Fmt.showDefaultsSummaryLine(defaults), chevron = true) {
            a.pushOverlay(Overlay.GlobalDefaults(fromFeedId = feedId))
        }
    }
}

/** Choosing what the default already is clears the override, so a setting toggled there and back follows the default again. */
@Composable
private fun ThisShowContent(a: Actions, s: ShowDetailState, prefs: FeedPrefs, defaults: ShowDefaults, set: (FeedPrefs) -> Unit) {
    val ctx = LocalContext.current
    val feedId = s.feed.id
    val effective = prefs.resolve(defaults)
    var advanced by rememberSaveable(feedId) { mutableStateOf(false) }
    var confirmImmediateDelete by remember(feedId) { mutableStateOf(false) }
    val playedDownloads by produceState(0, feedId, s.episodes) {
        value = withContext(Dispatchers.IO) { runCatching { a.c.countPlayedDownloads(feedId) }.getOrDefault(0) }
    }
    fun applyDelete(p: AutoDeletePolicy) = set(prefs.copy(autoDeletePolicy = if (p == defaults.autoDeletePolicy) null else p))
    // Also for Reset: going back to a "Right away" default can delete files just the same.
    fun pickDelete(p: AutoDeletePolicy) {
        if (p == AutoDeletePolicy.IMMEDIATE && effective.autoDeletePolicy != p && playedDownloads > 0) confirmImmediateDelete = true
        else applyDelete(p)
    }

    // 1. Check for new episodes (pause for offline / self-hosted / completed archive shows)
    val refreshScope = scopeOf(prefs.isAutoRefreshCustom)
    SettingBlock(refreshScope) {
        SwitchRow(
            "Check for new episodes",
            if (prefs.isAutoRefreshCustom) "Custom · ${if (effective.autoRefresh) "On" else "Paused"} · Default is ${if (defaults.autoRefresh) "On" else "Paused"}"
            else if (effective.autoRefresh) "Default · Automatically check this feed" else "Default · Paused",
            effective.autoRefresh, { v -> set(prefs.copy(autoRefresh = if (v == defaults.autoRefresh) null else v)) },
            refreshScope, onReset = { set(prefs.copy(autoRefresh = null)) },
        )
    }
    // 2. Auto-download and keep N: one override between them
    val downloadScope = scopeOf(prefs.isAutoDownloadCustom)
    SettingBlock(downloadScope) {
        SwitchRow(
            "Download new episodes",
            (if (prefs.isAutoDownloadCustom) "Custom · " else "Default · ") + when {
                effective.autoDownload -> Fmt.keepLatest(effective.keepCount)
                prefs.isAutoDownloadCustom -> "Off · Default is ${if (defaults.autoDownload) "On" else "Off"}"
                else -> "Stream until you download"
            },
            effective.autoDownload,
            { on ->
                set(
                    if (on == defaults.autoDownload && (!on || effective.keepCount == defaults.autoDownloadKeep)) prefs.copy(autoDownload = null, keepCount = null)
                    else prefs.copy(autoDownload = on, keepCount = if (on) effective.keepCount else null),
                )
            },
            downloadScope, onReset = { set(prefs.copy(autoDownload = null, keepCount = null)) },
        )
        if (effective.autoDownload) KeepStepper(effective.keepCount) { n ->
            set(
                if (effective.autoDownload == defaults.autoDownload && n == defaults.autoDownloadKeep) prefs.copy(autoDownload = null, keepCount = null)
                else prefs.copy(autoDownload = true, keepCount = n),
            )
        }
    }
    // 3. Auto-delete after playing
    val deleteScope = scopeOf(prefs.isAutoDeleteCustom)
    SettingBlock(deleteScope) {
        SettingHeader(
            "Delete after playing",
            if (prefs.isAutoDeleteCustom) "Custom · Default is ${Fmt.autoDeleteShortLabel(defaults.autoDeletePolicy)}"
            else "Default · ${Fmt.autoDeleteShortLabel(defaults.autoDeletePolicy)}",
            deleteScope,
        ) { if (prefs.isAutoDeleteCustom) ResetButton("Delete after playing") { pickDelete(defaults.autoDeletePolicy) } }
        DeletePolicyButtons(effective.autoDeletePolicy, deleteScope) { pickDelete(it) }
    }
    // 4. Remove ads
    val adsScope = scopeOf(prefs.isRemoveAdsCustom)
    SettingBlock(adsScope) {
        SwitchRow(
            "Remove ads",
            if (prefs.isRemoveAdsCustom) "Custom · ${if (effective.removeAds) "Ads cut" else "Ads kept"} · Default is ${if (defaults.removeAds) "On" else "Off"}"
            else if (effective.removeAds) "Default · Cut inserted ads while playing" else "Default · Play episodes as published",
            effective.removeAds, { v -> set(prefs.copy(removeAds = if (v == defaults.removeAds) null else v)) },
            adsScope, onReset = { set(prefs.copy(removeAds = null)) },
        )
    }
    // 5. Playback speed: shown here, changed while listening
    val speedScope = scopeOf(prefs.isPlaybackSpeedCustom)
    SettingBlock(speedScope) {
        val adjust = "Adjust from the player speed button"
        SettingHeader(
            "Playback speed",
            if (prefs.isPlaybackSpeedCustom) "Custom · ${Fmt.speed(effective.playbackSpeed)} · Default is ${Fmt.speed(defaults.playbackSpeed)}"
            else "Default · ${Fmt.speed(effective.playbackSpeed)} · $adjust",
            speedScope, hint = if (prefs.isPlaybackSpeedCustom) adjust else null,
        ) {
            if (prefs.isPlaybackSpeedCustom) {
                ResetButton("Playback speed") { set(prefs.copy(playbackSpeed = null)) }
                Spacer(Modifier.width(4.dp))
            }
            SpeedPill(effective.playbackSpeed, prefs.isPlaybackSpeedCustom)
        }
    }

    HorizontalDivider(Modifier.padding(vertical = 8.dp))

    ListItem(
        headlineContent = { Text("Advanced") },
        supportingContent = if (advanced) null else ({
            Text("Fetch as ${prefs.userAgent.label} · Check right at release ${if (prefs.pinnedExactWake) "on" else "off"}")
        }),
        leadingContent = { Icon(Icons.Rounded.Tune, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
        trailingContent = { Icon(if (advanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(role = Role.Button, onClickLabel = if (advanced) "Collapse" else "Expand") { advanced = !advanced },
    )
    AnimatedVisibility(advanced) {
        Column(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) {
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
            // Exact wake at release only means something while the show is being checked.
            if (effective.autoRefresh) SwitchRow(
                "Check right at release",
                "Wake exactly when new episodes usually appear" + (Fmt.cadence(s.feed).takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""),
                prefs.pinnedExactWake, { set(prefs.copy(pinnedExactWake = it)) },
            )
        }
    }
    SheetItem(Icons.Rounded.AddToHomeScreen, "Pin to home screen", "One tap plays the latest episode") {
        if (!PodsShortcuts.requestPin(ctx, s.feed)) a.snack("This launcher can't pin shortcuts")
        a.dismiss()
    }
    if (s.feed.archived) SheetItem(Icons.Rounded.Unarchive, "Unarchive") { a.c.setFeedArchived(feedId, false); a.dismiss() }
    else SheetItem(Icons.Rounded.Archive, "Archive", "Hide this show and stop checking for new episodes") {
        a.c.setFeedArchived(feedId, true)
        a.dismiss()
        a.vm.onFeedRemoved(feedId)
        a.snack("Archived ${s.feed.title}", "Undo") { a.c.setFeedArchived(feedId, false) }
    }
    SheetItem(Icons.Rounded.Delete, "Unsubscribe", tint = MaterialTheme.colorScheme.error) {
        a.c.unsubscribeFeed(feedId)
        a.dismiss()
        a.vm.onFeedRemoved(feedId)
        a.snack("Unsubscribed from ${s.feed.title}", "Undo") { a.c.restoreFeed(feedId) }
    }

    if (confirmImmediateDelete) ConfirmDialog(
        "Delete played downloads?", Fmt.autoDeleteConfirmBody(playedDownloads), "Delete & switch",
        onDismiss = { confirmImmediateDelete = false },
    ) { applyDelete(AutoDeletePolicy.IMMEDIATE) }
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

/** How a setting's control is drawn: following the defaults (quiet), or set here (full colour). */
private enum class Scope { INHERITED, CUSTOM, PLAIN }

private fun scopeOf(custom: Boolean) = if (custom) Scope.CUSTOM else Scope.INHERITED

/** One setting and whatever belongs under it. A custom one gets the 3 dp accent rail and a warm tint; neighbours join into one rail. */
@Composable
private fun SettingBlock(scope: Scope = Scope.PLAIN, content: @Composable ColumnScope.() -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    val rail = if (scope != Scope.CUSTOM) Modifier else Modifier
        .background(accent.copy(alpha = 0.06f))
        .drawBehind {
            val w = 3.dp.toPx()
            drawRect(accent, Offset(if (layoutDirection == LayoutDirection.Rtl) size.width - w else 0f, 0f), Size(w, size.height))
        }
    Column(Modifier.fillMaxWidth().then(rail), content = content)
}

/** Title, what it's doing now, then the reset button and control. [modifier] makes the whole row tappable. */
@Composable
private fun SettingHeader(
    title: String, detail: String, scope: Scope, modifier: Modifier = Modifier, hint: String? = null,
    trailing: @Composable RowScope.() -> Unit = {},
) = Row(
    modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 24.dp, vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Text(
            title, style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (scope == Scope.INHERITED) 0.82f else 1f),
        )
        if (detail.isNotBlank()) Text(
            detail, style = MaterialTheme.typography.bodySmall,
            color = if (scope == Scope.CUSTOM) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Spacer(Modifier.width(8.dp))
    trailing()
}

/** A [SettingHeader] with a switch; [onReset] adds the button back to the default while the setting is custom. */
@Composable
private fun SwitchRow(
    title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit,
    scope: Scope = Scope.PLAIN, onReset: (() -> Unit)? = null,
) = SettingHeader(title, detail, scope, Modifier.toggleable(value = checked, role = Role.Switch, onValueChange = onChange)) {
    if (scope == Scope.CUSTOM && onReset != null) ResetButton(title, onReset)
    Spacer(Modifier.width(4.dp))
    val scheme = MaterialTheme.colorScheme
    Switch(
        checked = checked, onCheckedChange = null,
        thumbContent = if (checked) ({ Icon(Icons.Rounded.Check, null, Modifier.size(SwitchDefaults.IconSize)) }) else null,
        colors = if (scope != Scope.INHERITED) SwitchDefaults.colors() else SwitchDefaults.colors(
            checkedThumbColor = scheme.onSurfaceVariant, checkedTrackColor = scheme.surfaceContainerHighest,
            checkedBorderColor = scheme.outline, checkedIconColor = scheme.surfaceContainerHighest,
            uncheckedThumbColor = scheme.outline, uncheckedTrackColor = Color.Transparent, uncheckedBorderColor = scheme.outline,
        ),
    )
}

/** A 40 dp tonal circle in a 48 dp target. */
@Composable
private fun CircleButton(icon: ImageVector, description: String, tint: Color, enabled: Boolean = true, onClick: () -> Unit) = Box(
    Modifier.size(48.dp).clip(CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = onClick).alpha(if (enabled) 1f else 0.38f),
    contentAlignment = Alignment.Center,
) {
    Box(Modifier.size(40.dp).background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape), contentAlignment = Alignment.Center) {
        Icon(icon, description, Modifier.size(20.dp), tint = tint)
    }
}

@Composable
private fun ResetButton(setting: String, onReset: () -> Unit) =
    CircleButton(Icons.Rounded.Replay, "Reset ${setting.lowercase()} to default", MaterialTheme.colorScheme.primary, onClick = onReset)

/** "− 3 + episodes", how many downloads to keep (1 to 50). */
@Composable
private fun KeepStepper(keep: Int, onChange: (Int) -> Unit) = Row(
    // The 48 dp targets overhang their circles by 4 dp, so 20 lines the first circle up with the text above.
    Modifier.padding(start = 20.dp, end = 24.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically,
) {
    CircleButton(Icons.Rounded.Remove, "Keep fewer", MaterialTheme.colorScheme.onSurface, enabled = keep > 1) { onChange(keep - 1) }
    Text(
        "$keep", style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"), fontWeight = FontWeight.SemiBold,
        textAlign = TextAlign.Center, modifier = Modifier.widthIn(min = 32.dp),
    )
    CircleButton(Icons.Rounded.Add, "Keep more", MaterialTheme.colorScheme.onSurface, enabled = keep < 50) { onChange(keep + 1) }
    Spacer(Modifier.width(8.dp))
    Text(if (keep == 1) "episode" else "episodes", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun DeletePolicyButtons(policy: AutoDeletePolicy, scope: Scope, onPick: (AutoDeletePolicy) -> Unit) {
    val opts = listOf(AutoDeletePolicy.IMMEDIATE, AutoDeletePolicy.AFTER_24H, AutoDeletePolicy.NEVER)
    val scheme = MaterialTheme.colorScheme
    val inherited = scope == Scope.INHERITED
    val colors = SegmentedButtonDefaults.colors(
        activeContainerColor = if (inherited) scheme.surfaceContainerHighest else scheme.primaryContainer,
        activeContentColor = if (inherited) scheme.onSurfaceVariant else scheme.onPrimaryContainer,
        inactiveContainerColor = Color.Transparent,
        inactiveContentColor = if (inherited) scheme.onSurfaceVariant else scheme.onSurface,
    )
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 12.dp)) {
        opts.forEachIndexed { i, p ->
            SegmentedButton(
                selected = policy == p, onClick = { onPick(p) },
                shape = SegmentedButtonDefaults.itemShape(i, opts.size), colors = colors,
            ) { Text(Fmt.autoDeleteShortLabel(p), maxLines = 1) }
        }
    }
}

@Composable
private fun SpeedPill(speed: Float, custom: Boolean = false) = Surface(
    shape = CircleShape,
    color = if (custom) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
    contentColor = if (custom) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Text(
        Fmt.speed(speed), style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"), maxLines = 1,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

/**
 * The defaults every show follows unless it has its own setting, each with how
 * many shows that is, then the episode display. The one editor for them,
 * whether opened from a show or from App Settings (the caller scrolls).
 * [sample], [feedArt] and [showTitle] feed the display preview when a show is at hand.
 *
 * Changes that reach far or delete files ask first.
 */
@Composable
private fun AllShowsDefaultsContent(a: Actions, sample: Episode? = null, feedArt: String? = null, showTitle: String? = null) {
    val defaults by a.c.showDefaults.collectAsState()
    val reach by a.c.showDefaultsSummary.collectAsState()
    val io = rememberCoroutineScope()
    var statsJob by remember { mutableStateOf<Job?>(null) }
    var confirmStop by remember { mutableStateOf(false) }
    var confirmDownload by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<PlayedDownloadsStats?>(null) }
    var speedOpen by remember { mutableStateOf(false) }

    // Edits start from the controller's current value, so quick taps never undo each other.
    fun set(deleteNow: Boolean = false, change: (ShowDefaults) -> ShowDefaults) {
        val now = a.c.showDefaults.value
        val next = change(now)
        if (next == now) return
        a.tick()
        a.c.updateShowDefaults(next, deletePlayedDownloadsNow = deleteNow)
    }
    fun pickDelete(p: AutoDeletePolicy) {
        statsJob?.cancel()
        if (p != AutoDeletePolicy.IMMEDIATE || defaults.autoDeletePolicy == p) { set { it.copy(autoDeletePolicy = p) }; return }
        statsJob = io.launch {
            // If the count fails, switch without deleting anything that's already there.
            val stats = withContext(Dispatchers.IO) { runCatching { a.c.getGlobalDefaultPlayedDownloadsStats() }.getOrDefault(PlayedDownloadsStats()) }
            if (stats.count > 0) confirmDelete = stats else set { it.copy(autoDeletePolicy = p) }
        }
    }

    Column(Modifier.fillMaxWidth()) {
        Surface(
            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f), contentColor = MaterialTheme.colorScheme.onSurface,
            shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.35f)),
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 8.dp),
        ) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Layers, null, tint = MaterialTheme.colorScheme.tertiary)
                Spacer(Modifier.width(12.dp))
                Text("Applies to shows using defaults. Shows with custom settings keep theirs.", style = MaterialTheme.typography.bodyMedium)
            }
        }

        SwitchRow(
            "Check for new episodes", Fmt.defaultsReach(reach.autoRefreshFollowCount, reach.autoRefreshCustomCount), defaults.autoRefresh,
            { on -> if (!on && reach.autoRefreshFollowCount > 0) confirmStop = true else set { it.copy(autoRefresh = on) } },
        )
        SwitchRow(
            "Download new episodes", Fmt.defaultsReach(reach.autoDownloadFollowCount, reach.autoDownloadCustomCount), defaults.autoDownload,
            { on -> if (on && reach.autoDownloadFollowCount > 0) confirmDownload = true else set { it.copy(autoDownload = on) } },
        )
        if (defaults.autoDownload) KeepStepper(defaults.autoDownloadKeep) { n -> set { it.copy(autoDownloadKeep = n) } }
        SettingHeader("Delete after playing", Fmt.defaultsReach(reach.autoDeleteFollowCount, reach.autoDeleteCustomCount), Scope.PLAIN)
        DeletePolicyButtons(defaults.autoDeletePolicy, Scope.PLAIN, ::pickDelete)
        SwitchRow(
            "Remove ads", Fmt.defaultsReach(reach.removeAdsFollowCount, reach.removeAdsCustomCount), defaults.removeAds,
            { on -> set { it.copy(removeAds = on) } },
        )
        SettingHeader(
            "Playback speed", Fmt.speedReach(defaults.playbackSpeed, reach.playbackSpeedFollowCount, reach.playbackSpeedCustomCount), Scope.PLAIN,
            Modifier.clickable(role = Role.Button, onClickLabel = if (speedOpen) "Hide speeds" else "Choose a speed") { speedOpen = !speedOpen },
        ) { SpeedPill(defaults.playbackSpeed) }
        AnimatedVisibility(speedOpen) {
            SpeedChips(defaults.playbackSpeed, Modifier.padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 12.dp)) { s ->
                a.tick()
                a.c.setGlobalPlaybackSpeed(s)
            }
        }

        HorizontalDivider(Modifier.padding(top = 8.dp))
        SectionLabel("All shows", "Episode display")
        EpisodeDisplaySection(a, sample, feedArt, showTitle ?: "")
    }

    if (confirmStop) ConfirmDialog(
        "Stop checking for new episodes?", Fmt.stopCheckingConfirmBody(reach.autoRefreshFollowCount, reach.autoRefreshCustomCount), "Turn off",
        onDismiss = { confirmStop = false },
    ) { set { it.copy(autoRefresh = false) } }
    if (confirmDownload) ConfirmDialog(
        "Download new episodes for all shows?", Fmt.autoDownloadConfirmBody(reach.autoDownloadFollowCount, defaults.autoDownloadKeep), "Turn on",
        onDismiss = { confirmDownload = false },
    ) { set { it.copy(autoDownload = true) } }
    confirmDelete?.let { stats ->
        fun switch(deleteNow: Boolean) {
            confirmDelete = null
            set(deleteNow) { it.copy(autoDeletePolicy = AutoDeletePolicy.IMMEDIATE) }
        }
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete played downloads?") },
            text = { Text(Fmt.globalImmediateDeleteConfirmBody(stats.count, stats.totalBytes)) },
            confirmButton = {
                // The dialog lays its buttons out in a wrapping row, so all three fit at any width.
                TextButton(onClick = { switch(deleteNow = false) }) { Text("Only from now on") }
                TextButton(onClick = { switch(deleteNow = true) }) { Text("Delete now", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ConfirmDialog(title: String, body: String, confirm: String, onDismiss: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = { Text(body) },
    confirmButton = { TextButton(onClick = { onDismiss(); onConfirm() }) { Text(confirm) } },
    dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
)

/** [AllShowsDefaultsContent] as a page. Opened from a show, that show's next unplayed episode is the display preview. */
@Composable
private fun GlobalDefaultsPage(a: Actions, fromFeedId: String?, onBack: () -> Unit) {
    val show = if (fromFeedId != null) rememberShow(a, fromFeedId) else null
    val sample = show?.episodes?.let { eps -> eps.firstOrNull { !it.played } ?: eps.firstOrNull() }
    PageHeader("Defaults for all shows", onBack)
    Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 12.dp)) {
        AllShowsDefaultsContent(a, sample, show?.feed?.imageUrl, show?.feed?.title)
    }
}

/** What to export: the feeds list for any podcast app, or everything Pods keeps. Then the system asks where to save it. */
@Composable
private fun ExportLibraryPage(a: Actions, onBack: () -> Unit) {
    var format by rememberSaveable { mutableStateOf(LibraryExportFormat.PODS_JSON) }
    var history by rememberSaveable { mutableStateOf(true) }
    val stats by produceState<LibraryExportStats?>(null) {
        value = withContext(Dispatchers.IO) { runCatching { a.c.getLibraryExportStats() }.getOrNull() }
    }
    val opml = format == LibraryExportFormat.OPML
    PageHeader("Export library", onBack)
    Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 12.dp)) {
        Column(Modifier.selectableGroup()) {
            ExportOption(
                "Feeds list only (OPML)", "Just your subscriptions, works in any podcast app",
                stats?.let { Fmt.exportFeedsCount(it) }, selected = opml,
            ) { format = LibraryExportFormat.OPML }
            ExportOption(
                "Full backup (JSON)", if (history) "Feeds, show settings, and listening progress" else "Feeds and show settings",
                stats?.let { Fmt.exportBackupCount(it, history) }, selected = !opml,
            ) { format = LibraryExportFormat.PODS_JSON }
        }
        AnimatedVisibility(!opml) {
            // Lined up with the option's text, past its radio button.
            Box(Modifier.padding(start = 36.dp)) {
                SwitchRow("Include playback history & positions", "", history, { a.tick(); history = it })
            }
        }
        Button(
            onClick = { a.tick(); a.act.exportLibrary(LibraryExportOptions(format, includePlaybackHistory = history)) },
            enabled = !a.vm.exporting && !(opml && stats?.activeFeedCount == 0),
            modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 16.dp).heightIn(min = 48.dp),
        ) { Text(if (a.vm.exporting) "Preparing…" else "Export") }
    }
}

/** [count] keeps its line while it's being looked up, so nothing moves when it arrives. */
@Composable
private fun ExportOption(title: String, detail: String, count: String?, selected: Boolean, onSelect: () -> Unit) = Row(
    Modifier.fillMaxWidth().selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
        .padding(horizontal = 24.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    RadioButton(selected = selected, onClick = null)
    Spacer(Modifier.width(16.dp))
    Column(Modifier.weight(1f)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            count ?: " ", style = MaterialTheme.typography.bodySmall,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * App Settings (opened from the Home top-row Settings button or For You's Smart Cache pill):
 * Feeds & Library first (Defaults for all shows, Add feed by URL, Export and Import library, Archived shows,
 * Downloads while there are any), then Smart Cache (Charging + Wi-Fi), then quiet Layer sync status
 * (action only when access needed or errored).
 */
@Composable
private fun AppSettingsPage(a: Actions, focusSmartCache: Boolean) {
    val home by a.c.homeState.collectAsState()
    val predictions by a.c.predictionsState.collectAsState()
    val defaults by a.c.showDefaults.collectAsState()
    val now = rememberMinute()
    val scrollState = rememberScrollState()
    var smartCacheY by remember { mutableIntStateOf(0) }
    var scrolledToCache by rememberSaveable(focusSmartCache) { mutableStateOf(false) }

    LaunchedEffect(focusSmartCache, smartCacheY) {
        if (focusSmartCache && !scrolledToCache && smartCacheY > 0) {
            scrolledToCache = true
            scrollState.scrollTo(smartCacheY)
        }
    }

    Column(Modifier.navigationBarsPadding().padding(bottom = 12.dp).verticalScroll(scrollState)) {
        Text("Settings", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp))

        // 1. Feeds & Library
        Text(
            "Feeds & library",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 2.dp),
        )
        SheetItem(Icons.Rounded.Layers, "Defaults for all shows", Fmt.showDefaultsSummaryLine(defaults), chevron = true) {
            a.pushOverlay(Overlay.GlobalDefaults())
        }
        SheetItem(Icons.Rounded.Link, "Add feed by URL", "Paste an RSS or podcast feed address") {
            a.vm.overlay = Overlay.AddByUrl
        }
        SheetItem(Icons.Rounded.FileUpload, "Export library", "Feeds list or full backup", chevron = true) {
            a.pushOverlay(Overlay.ExportLibrary)
        }
        SheetItem(Icons.Rounded.FileOpen, "Import library", "Feeds, settings, or OPML file") {
            a.dismiss()
            a.act.startLibraryImport()
        }
        SheetItem(
            Icons.Rounded.Archive,
            "Archived shows",
            if (home.archivedCount > 0) "${Fmt.count(home.archivedCount)} archived" else "None archived",
        ) {
            a.dismiss()
            a.vm.openArchived()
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
            if (home.sync.mode != LayerSyncMode.STANDALONE) {
                TextButton(onClick = { a.dismiss(); a.act.openTrash() }) {
                    Text("Trash")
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
    val icon = when (sync.mode) {
        LayerSyncMode.STANDALONE -> Icons.Rounded.Smartphone
        LayerSyncMode.OFFERED -> Icons.Rounded.Sync
        LayerSyncMode.CONNECTED -> when {
            st.isError -> Icons.Rounded.SyncProblem
            sync.stale -> Icons.Rounded.CloudOff
            else -> Icons.Rounded.CloudDone
        }
    }
    val tint = when {
        st.isError -> MaterialTheme.colorScheme.error
        sync.mode == LayerSyncMode.CONNECTED && !sync.stale -> MaterialTheme.colorScheme.primary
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
                if (sync.mode == LayerSyncMode.OFFERED) a.act.requestLayer()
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
