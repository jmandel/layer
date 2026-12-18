package dev.mandel.layer.pods.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Downloading
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.RemoveDone
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.ShowDetailState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One show: a compact header (art, cadence, ⟳, settings) over every episode we
 * have ever seen for it, newest first. Tap plays, long-press acts, tapping
 * the art selects (the selection bar takes the mini-player's place).
 *
 * Never blank: opening a show asks for its feed if it has never loaded, and
 * an empty list always says why (loading, failed with Retry, or truly empty
 * with Refresh). A failed refresh over existing episodes is a quiet banner.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShowScreen(a: Actions, feedId: String, bottom: PaddingValues) {
    val state by remember(feedId) { a.c.observeShow(feedId) }.collectAsState(null)
    val playback by a.c.playbackState.collectAsState()
    val display by a.c.episodeDisplayPrefs.collectAsState()
    val now = rememberMinute()
    val vm = a.vm
    val s = state
    val refresh = { a.tick(); a.c.refreshFeed(feedId) }

    // Unfetched (fresh from a Layer import, or added by URL): fetch this one first.
    LaunchedEffect(feedId) { a.c.ensureFeedLoaded(feedId) }

    Column(Modifier.fillMaxSize()) {
        ShowHeader(a, s, feedId, onRefresh = refresh)
        Hairline(s?.isRefreshing == true, null)
        if (s == null) return@Column
        val bannerError = s.lastFetchError?.takeIf { s.episodes.isNotEmpty() && !s.isRefreshing }
        var lastBanner by remember(feedId) { mutableStateOf("") }
        if (bannerError != null) lastBanner = bannerError
        AnimatedVisibility(bannerError != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            ErrorBanner(Fmt.fetchError(lastBanner), onRetry = refresh)
        }
        val selecting = vm.selecting && vm.selectionFeed == feedId
        val listState = rememberLazyListState()
        PullToRefreshBox(isRefreshing = false, onRefresh = refresh) {
            LazyColumn(state = listState, contentPadding = bottom, modifier = Modifier.fillMaxSize()) {
                val error = s.lastFetchError ?: s.feed.lastError
                when (Fmt.showBody(s.episodes.size, s.isRefreshing, s.feed.lastRefreshAt, error)) {
                    ShowBody.LIST -> {}
                    ShowBody.LOADING -> item(key = "state") {
                        PaneState(
                            "Loading episodes…", Fmt.host(s.feed.url).ifEmpty { "Fetching feed" },
                            Modifier.fillParentMaxSize(0.7f).fillMaxWidth(), spinner = true,
                            // Not fetching right now (offline, queued behind others)? Offer the nudge.
                            action = if (s.isRefreshing) null else "Refresh", onAction = refresh,
                        )
                    }
                    ShowBody.ERROR -> item(key = "state") {
                        PaneState(
                            "Couldn't load episodes", Fmt.fetchError(error.orEmpty()),
                            Modifier.fillParentMaxSize(0.7f).fillMaxWidth(), action = "Retry", primary = true, onAction = refresh,
                        )
                    }
                    ShowBody.EMPTY -> item(key = "state") {
                        PaneState(
                            "No episodes found", "The feed loaded but lists no episodes",
                            Modifier.fillParentMaxSize(0.7f).fillMaxWidth(), action = "Refresh", onAction = refresh,
                        )
                    }
                }
                items(s.episodes, key = { it.id }) { ep ->
                    val current = playback.episode?.let { it.id == ep.id && it.feedId == ep.feedId } == true
                    EpisodeRow(
                        a, ep, s.feed.imageUrl, s.feed.title, now, current, playback.isPlaying, display,
                        selecting = selecting, selected = selecting && ep.id in vm.selected,
                        onSelect = { a.tick(); vm.toggleSelect(feedId, ep.id) }, fromShow = true,
                    )
                }
            }
        }
    }
}

/** A refresh failed but older episodes are still here: say so quietly, one tap to retry. */
@Composable
private fun ErrorBanner(message: String, onRetry: () -> Unit) = Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.ErrorOutline, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
        Spacer(Modifier.width(10.dp))
        Text(
            "Couldn't refresh · $message", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(vertical = 8.dp),
        )
        TextButton(onClick = onRetry) { Text("Retry") }
    }
}

@Composable
private fun ShowHeader(a: Actions, s: ShowDetailState?, feedId: String, onRefresh: () -> Unit) {
    val vm = a.vm
    val selecting = vm.selecting && vm.selectionFeed == feedId
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { vm.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        if (s != null) Artwork(s.feed.imageUrl, s.feed.title, Modifier.size(56.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                s?.feed?.title ?: "", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            val line = when {
                selecting -> "${vm.selected.size} selected"
                s != null -> listOf(
                    Fmt.cadenceLine(s.feed),
                    // "N new" only says something when some have been heard.
                    if (s.feed.unplayedCount > 0 && s.feed.unplayedCount < s.feed.episodeCount) "${s.feed.unplayedCount} new" else "",
                ).filter { it.isNotBlank() }.joinToString(" · ")
                else -> ""
            }
            Text(
                line, style = MaterialTheme.typography.bodySmall,
                color = if (selecting) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (selecting && s != null) {
            TextButton(onClick = { vm.selectAll(feedId, s.episodes.map { it.id }) }) { Text("All") }
        } else {
            val refreshing = s?.isRefreshing == true
            IconButton(onClick = onRefresh, enabled = !refreshing) {
                RefreshIcon(refreshing, description = if (refreshing) "Checking for new episodes" else "Check for new episodes")
            }
            IconButton(onClick = { a.showSettings(feedId) }) { Icon(Icons.Filled.Tune, "Show and episode display settings") }
        }
    }
}

/** Replaces the mini-player while selecting, so bottom bars never stack. */
@Composable
fun SelectionBar(a: Actions, feedId: String) {
    val state by remember(feedId) { a.c.observeShow(feedId) }.collectAsState(null)
    val vm = a.vm
    val eps = state?.episodes.orEmpty()
    val chosen = eps.filter { it.id in vm.selected }
    val pairs = chosen.map { it.feedId to it.id }
    val allPlayed = chosen.isNotEmpty() && chosen.all { it.played }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 2.dp) {
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().height(64.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            BarAction(Icons.Filled.Close, "Cancel") { vm.clearSelection() }
            BarAction(Icons.Filled.Download, "Download") {
                val todo = chosen.filter { it.downloadState != DownloadState.DOWNLOADED }.map { it.feedId to it.id }
                if (todo.size > 5) vm.overlay = Overlay.ConfirmDownload(feedId, todo, all = false)
                else { a.c.enqueueDownloads(todo); a.snack(if (todo.size == 1) "Downloading 1 episode" else "Downloading ${todo.size} episodes") }
                vm.clearSelection()
            }
            BarAction(Icons.AutoMirrored.Filled.PlaylistAdd, "Queue") {
                a.c.addToQueue(pairs)
                a.snack(if (pairs.size == 1) "Added to Up Next" else "Added ${pairs.size} to Up Next")
                vm.clearSelection()
            }
            BarAction(if (allPlayed) Icons.Filled.RemoveDone else Icons.Filled.DoneAll, if (allPlayed) "Unplayed" else "Played") {
                a.c.markPlayed(pairs, !allPlayed)
                a.snack(
                    (if (allPlayed) "Marked unplayed" else "Marked played") + if (pairs.size > 1) " (${pairs.size})" else "",
                    "Undo",
                ) { a.c.markPlayed(pairs, allPlayed) }
                vm.clearSelection()
            }
            BarAction(Icons.Filled.Downloading, "All") {
                val todo = eps.filter { it.downloadState != DownloadState.DOWNLOADED }.map { it.feedId to it.id }
                vm.overlay = Overlay.ConfirmDownload(feedId, todo, all = true)
            }
        }
    }
}

@Composable
private fun BarAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    TextButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null, Modifier.size(22.dp))
            Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
}

/** Download many: say how many and how big before starting. */
@Composable
fun ConfirmDownloadDialog(a: Actions, o: Overlay.ConfirmDownload) {
    var bytes by remember(o) { mutableStateOf<Long?>(null) }
    LaunchedEffect(o) { bytes = withContext(Dispatchers.IO) { runCatching { a.c.estimateDownloadBytes(o.episodes) }.getOrDefault(0L) } }
    val n = o.episodes.size
    AlertDialog(
        onDismissRequest = { a.dismiss() },
        title = { Text(if (o.all) "Download all $n episodes?" else "Download $n episodes?") },
        text = {
            Text(
                when (val b = bytes) {
                    null -> "Working out the size…"
                    0L -> "Size unknown. Downloads continue in the background on any network."
                    else -> "About ${Fmt.bytes(b)}. Downloads continue in the background."
                },
            )
        },
        confirmButton = {
            TextButton(enabled = n > 0, onClick = {
                a.c.enqueueDownloads(o.episodes)
                a.vm.clearSelection()
                a.dismiss()
                a.snack("Downloading $n episodes")
            }) { Text("Download") }
        },
        dismissButton = { TextButton(onClick = { a.dismiss() }) { Text("Cancel") } },
    )
}
