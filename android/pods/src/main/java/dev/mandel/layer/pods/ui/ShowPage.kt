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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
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
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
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
 * One show: a compact header (art, cadence, settings) over every episode we
 * have ever seen for it, newest first. Tap opens the episode, ▶ plays,
 * long-press acts (incl. Select; the selection bar then takes the
 * mini-player's place). Pull down to refresh.
 *
 * Never blank: opening a show automatically hydrates from SQLite or triggers
 * an unconditional refresh if empty, showing at most one progress indicator
 * (the 2 dp hairline over existing episodes, or a single centered spinner
 * while empty).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShowScreen(a: Actions, feedId: String, bottom: PaddingValues) {
    val state by remember(feedId) { a.c.observeShow(feedId) }.collectAsState(initial = remember(feedId) { a.c.peekShow(feedId) })
    val now = rememberNowPlaying(a.c)
    val display by a.c.episodeDisplayPrefs.collectAsState()
    val minute = rememberMinute()
    val vm = a.vm
    val s = state
    val refresh = { a.tick(); a.c.refreshFeed(feedId) }

    // Unfetched or empty show: automatically trigger an unconditional refresh (deduplicated & cooldown-guarded).
    LaunchedEffect(feedId) { a.c.ensureFeedLoaded(feedId) }
    LaunchedEffect(feedId, s?.episodesLoaded, s?.episodes?.isEmpty()) {
        if (s != null && s.episodesLoaded && s.episodes.isEmpty() && !s.isRefreshing) {
            a.c.ensureFeedLoaded(feedId)
        }
    }

    val error = s?.let { it.lastFetchError ?: it.feed.lastError }
    val body = s?.let { Fmt.showBody(it.episodes.size, it.isRefreshing, it.feed.lastRefreshAt, error, it.episodesLoaded) }

    Column(Modifier.fillMaxSize()) {
        ShowHeader(a, s, feedId)
        // One indicator per fact: show the 2 dp hairline only when refreshing over existing episodes;
        // when empty and loading, the single centered spinner owns the loading indicator.
        Hairline(active = s?.isRefreshing == true && body == ShowBody.LIST, fraction = null)
        if (s == null) {
            PaneState("Loading show…", "", Modifier.fillMaxWidth().weight(1f), spinner = true)
            return@Column
        }
        val bannerError = s.lastFetchError?.takeIf { s.episodes.isNotEmpty() && !s.isRefreshing }
        var lastBanner by remember(feedId) { mutableStateOf("") }
        if (bannerError != null) lastBanner = bannerError
        AnimatedVisibility(bannerError != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            ErrorBanner(Fmt.fetchError(lastBanner), onRetry = refresh)
        }
        val selecting = vm.selecting && vm.selectionFeed == feedId
        val listState = rememberLazyListState()
        val pullState = rememberPullToRefreshState()
        PullToRefreshBox(
            isRefreshing = s.isRefreshing,
            onRefresh = refresh,
            state = pullState,
            indicator = {
                // Only draw pull-drag indicator while actively dragging before refresh starts;
                // once refreshing, the single 2 dp hairline (or centered spinner) owns progress.
                if (!s.isRefreshing) {
                    PullToRefreshDefaults.Indicator(
                        state = pullState,
                        isRefreshing = false,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                }
            },
        ) {
            LazyColumn(state = listState, contentPadding = bottom, modifier = Modifier.fillMaxSize()) {
                when (body) {
                    ShowBody.LIST, null -> {}
                    ShowBody.LOADING -> item(key = "state", contentType = "state") {
                        PaneState(
                            title = "Loading episodes…",
                            subtitle = Fmt.host(s.feed.url).ifEmpty { "Fetching feed" },
                            modifier = Modifier.fillMaxWidth().fillParentMaxHeight(0.65f),
                            spinner = true,
                        )
                    }
                    ShowBody.ERROR -> item(key = "state", contentType = "state") {
                        PaneState(
                            title = "Couldn't load episodes",
                            subtitle = Fmt.fetchError(error.orEmpty()),
                            modifier = Modifier.fillMaxWidth().fillParentMaxHeight(0.65f),
                            action = "Retry",
                            primary = true,
                            onAction = refresh,
                        )
                    }
                    ShowBody.EMPTY -> item(key = "state", contentType = "state") {
                        PaneState(
                            title = "No episodes found",
                            subtitle = "This feed doesn't list any playable episodes yet.",
                            modifier = Modifier.fillMaxWidth().fillParentMaxHeight(0.65f),
                            action = "Refresh",
                            onAction = refresh,
                        )
                    }
                }
                items(s.episodes, key = { it.id }, contentType = { "episode" }) { ep ->
                    EpisodeRow(
                        a, ep, s.feed.imageUrl, s.feed.title, minute, now.isCurrent(ep), now.playing, display,
                        selecting = selecting, selected = selecting && ep.id in vm.selected,
                        onSelect = { a.tick(); vm.toggleSelect(feedId, ep.id) }, fromShow = true,
                        loading = now.loading,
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
private fun ShowHeader(a: Actions, s: ShowDetailState?, feedId: String) {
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
            IconButton(onClick = { a.showSettings(feedId) }) { Icon(Icons.Filled.Tune, "Show and episode display settings") }
        }
    }
}

/** Replaces the mini-player while selecting, so bottom bars never stack. */
@Composable
fun SelectionBar(a: Actions, feedId: String) {
    val state by remember(feedId) { a.c.observeShow(feedId) }.collectAsState(initial = remember(feedId) { a.c.peekShow(feedId) })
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
                else if (todo.isNotEmpty()) { a.c.enqueueDownloads(todo); a.snack(if (todo.size == 1) "Downloading 1 episode" else "Downloading ${todo.size} episodes") }
                vm.clearSelection()
            }
            BarAction(if (allPlayed) Icons.Filled.RemoveDone else Icons.Filled.DoneAll, if (allPlayed) "Unplayed" else "Played") {
                a.markPlayedBatch(pairs, !allPlayed)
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
    TextButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
    ) {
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
