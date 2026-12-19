package dev.mandel.layer.pods.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Downloading
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.RemoveDone
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.ShowDetailState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val SHOW_LOADING_SPINNER_DELAY_MS = 120L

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
 *
 * Unfolded, beside its list there's nothing to go back to ([showBack] false);
 * beside an episode of its own, that row is marked ([openEpisode]).
 */
@Composable
fun ShowScreen(a: Actions, feedId: String, bottom: PaddingValues, showBack: Boolean = true, openEpisode: String? = null) {
    val state by remember(feedId) { a.c.observeShow(feedId) }.collectAsState(initial = remember(feedId) { a.c.peekShow(feedId) })
    val now = rememberNowPlaying(a.c)
    val display by a.c.episodeDisplayPrefs.collectAsState()
    val minute = rememberMinute()
    val vm = a.vm
    val s = state
    val autoRefresh = s?.effectivePrefs?.autoRefresh ?: true
    val refresh = {
        a.tick()
        val paused = s?.effectivePrefs?.autoRefresh == false
        a.c.refreshFeed(
            feedId = feedId,
            onError = if (paused) ({ err -> a.snack("Couldn't refresh · ${Fmt.fetchError(err)}") }) else null,
        )
    }
    val pauseUpdates = {
        s?.let { current ->
            a.tick()
            val prevOverride = current.prefs.autoRefresh
            a.c.updateFeedPrefs(current.prefs.copy(autoRefresh = false))
            a.snack("Updates paused", "Undo") {
                val latestPrefs = a.c.peekShow(feedId)?.prefs ?: current.prefs
                a.c.updateFeedPrefs(latestPrefs.copy(autoRefresh = prevOverride), refreshAfter = true)
            }
        }
        Unit
    }
    var searchOpen by rememberSaveable(feedId) { mutableStateOf(false) }
    var searchQuery by rememberSaveable(feedId) { mutableStateOf("") }
    val searchFocusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val closeSearch = {
        searchQuery = ""
        searchOpen = false
        focusManager.clearFocus()
    }

    // Back closes in-feed search before popping ShowPage.
    BackHandler(enabled = searchOpen && !vm.selecting) { closeSearch() }

    LaunchedEffect(searchOpen) {
        if (searchOpen) runCatching { searchFocusRequester.requestFocus() }
    }

    val error = if (!autoRefresh) null else s?.let { it.lastFetchError ?: it.feed.lastError }
    val errorUi = Fmt.showError(error)
    val body = s?.let { Fmt.showBody(it.episodes.size, it.isRefreshing, it.feed.lastRefreshAt, error, it.episodesLoaded, autoRefresh) }

    // Unfetched or empty show: automatically trigger an unconditional refresh (deduplicated & cooldown-guarded).
    // Also clears & silently retries ephemeral transient offline errors once connectivity returns.
    LaunchedEffect(feedId) {
        if (s?.effectivePrefs?.autoRefresh != false) a.c.ensureFeedLoaded(feedId)
    }
    LaunchedEffect(feedId, s?.episodesLoaded, s?.episodes?.isEmpty(), s?.effectivePrefs?.autoRefresh, error == null) {
        if (s != null && s.effectivePrefs.autoRefresh && s.episodesLoaded && s.episodes.isEmpty() && !s.isRefreshing && error == null) {
            a.c.ensureFeedLoaded(feedId)
        }
    }

    // Classic 120 ms anti-flash delay for local WAL hydration (~3 ms) so cold-tapping an uncached
    // show paints the full list on the next frame with zero spinner flash and zero partial-list flash.
    val delaySpinner = s != null && body != null && Fmt.shouldDelayShowSpinner(body, s.episodesLoaded, s.feed.lastRefreshAt)
    var spinnerDelayElapsed by remember(feedId) { mutableStateOf(false) }
    LaunchedEffect(feedId, body, delaySpinner) {
        if (body != ShowBody.LOADING) {
            spinnerDelayElapsed = false
        } else if (!delaySpinner) {
            spinnerDelayElapsed = true
        } else {
            spinnerDelayElapsed = false
            delay(SHOW_LOADING_SPINNER_DELAY_MS)
            spinnerDelayElapsed = true
        }
    }
    val showLoadingSpinner = body == ShowBody.LOADING && (!delaySpinner || spinnerDelayElapsed)

    // Off-main real-time filtering across ALL episodes in this feed (zero main-thread jank, and zero
    // 1-frame produceState lag when searchQuery is blank).
    val allEpisodes = s?.episodes.orEmpty()
    val searchMatches by produceState(initialValue = allEpisodes, allEpisodes, searchQuery, minute) {
        if (searchQuery.isNotBlank()) {
            value = withContext(Dispatchers.Default) {
                Fmt.filterShowEpisodes(allEpisodes, searchQuery, now = minute)
            }
        }
    }
    val filteredEpisodes = if (searchQuery.isBlank()) allEpisodes else searchMatches

    Column(Modifier.fillMaxSize()) {
        ShowHeader(
            a = a,
            s = s,
            feedId = feedId,
            searchOpen = searchOpen,
            showBack = showBack,
            onToggleSearch = {
                if (searchOpen) closeSearch() else searchOpen = true
            },
        )
        AnimatedVisibility(
            visible = searchOpen && s != null,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            ShowSearchBar(
                showTitle = s?.feed?.title.orEmpty(),
                query = searchQuery,
                matchCount = filteredEpisodes.size,
                totalCount = if (s?.episodesLoaded == true) allEpisodes.size else 0,
                focusRequester = searchFocusRequester,
                onChange = { searchQuery = it },
                onClearOrClose = {
                    if (searchQuery.isNotEmpty()) searchQuery = "" else closeSearch()
                },
            )
        }
        // One indicator per fact: show the 2 dp hairline while refreshing OR while hydrating full
        // SQLite episodes over a partial peekShow stub (never mistake 1-3 cached episodes for a complete feed!).
        Hairline(active = (s?.isRefreshing == true || s?.episodesLoaded == false) && body == ShowBody.LIST, fraction = null)
        if (s == null) {
            PaneState("Loading show…", "", Modifier.fillMaxWidth().weight(1f), spinner = true)
            return@Column
        }
        val bannerError = if (!s.effectivePrefs.autoRefresh || s.episodes.isEmpty() || s.isRefreshing) {
            null
        } else {
            Fmt.showError(s.lastFetchError)
        }
        var lastBanner by remember(feedId) { mutableStateOf<ShowErrorUi?>(null) }
        if (bannerError != null) lastBanner = bannerError
        AnimatedVisibility(bannerError != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            lastBanner?.let { ErrorBanner(it, onRetry = refresh, onPause = pauseUpdates) }
        }
        val selecting = vm.selecting && vm.selectionFeed == feedId
        val listState = rememberLazyListState()
        // Keep the top anchored when hydrating full SQLite episodes around a partial peekShow stub.
        val firstEpisodeId = filteredEpisodes.firstOrNull()?.id
        DisposableEffect(firstEpisodeId) {
            if (listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0) {
                listState.requestScrollToItem(0)
            }
            onDispose {}
        }
        LaunchedEffect(searchQuery) {
            if (searchOpen) listState.scrollToItem(0)
        }
        PodsPullToRefresh(refreshing = s.isRefreshing, onRefresh = refresh) {
            val isFiltering = searchOpen && searchQuery.isNotBlank()
            LazyColumn(state = listState, contentPadding = bottom, modifier = Modifier.fillMaxSize()) {
                when {
                    isFiltering && s.episodesLoaded && filteredEpisodes.isEmpty() -> item(key = "no-match", contentType = "state") {
                        PaneState(
                            title = "No matching episodes",
                            subtitle = "Nothing in ${s.feed.title} matches \"${searchQuery.trim()}\"",
                            modifier = Modifier.fillMaxWidth().fillParentMaxHeight(0.55f),
                            action = "Clear search",
                            onAction = { searchQuery = "" },
                        )
                    }
                    body == ShowBody.LIST || body == null -> {}
                    body == ShowBody.LOADING -> if (showLoadingSpinner) {
                        item(key = "state", contentType = "state") {
                            PaneState(
                                title = "Loading episodes…",
                                subtitle = Fmt.host(s.feed.url).ifEmpty { "Fetching feed" },
                                modifier = Modifier.fillMaxWidth().fillParentMaxHeight(0.65f),
                                spinner = true,
                            )
                        }
                    }
                    body == ShowBody.ERROR -> item(key = "state", contentType = "state") {
                        PaneState(
                            title = "Couldn't load episodes",
                            subtitle = errorUi?.message ?: Fmt.fetchError(error.orEmpty()),
                            modifier = Modifier.fillMaxWidth().fillParentMaxHeight(0.65f),
                            action = "Retry",
                            primary = true,
                            onAction = refresh,
                            secondaryAction = if (errorUi?.canPause == true) "Pause updates" else null,
                            onSecondary = pauseUpdates,
                        )
                    }
                    body == ShowBody.EMPTY -> item(key = "state", contentType = "state") {
                        PaneState(
                            title = if (autoRefresh) "No episodes found" else "No episodes yet",
                            subtitle = if (autoRefresh) {
                                "This feed doesn't list any playable episodes yet."
                            } else {
                                "Updates are paused for this show."
                            },
                            modifier = Modifier.fillMaxWidth().fillParentMaxHeight(0.65f),
                            action = "Refresh",
                            onAction = refresh,
                        )
                    }
                }
                items(filteredEpisodes, key = { it.id }, contentType = { "episode" }) { ep ->
                    EpisodeRow(
                        a, ep, s.feed.imageUrl, s.feed.title, minute, now.isCurrent(ep), now.playing, display,
                        selecting = selecting, selected = selecting && ep.id in vm.selected,
                        onSelect = { a.tick(); vm.toggleSelect(feedId, ep.id) }, fromShow = true,
                        loading = now.loading, active = ep.id == openEpisode,
                    )
                }
            }
        }
    }
}

@Composable
private fun ShowSearchBar(
    showTitle: String,
    query: String,
    matchCount: Int,
    totalCount: Int,
    focusRequester: FocusRequester,
    onChange: (String) -> Unit,
    onClearOrClose: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 6.dp)) {
        TextField(
            value = query,
            onValueChange = onChange,
            modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
            placeholder = {
                Text(
                    text = if (showTitle.isNotBlank()) "Search $showTitle" else "Search episodes",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            leadingIcon = { Icon(Icons.Rounded.Search, null) },
            trailingIcon = {
                IconButton(onClick = onClearOrClose) {
                    Icon(Icons.Rounded.Clear, if (query.isNotEmpty()) "Clear search" else "Close search")
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            colors = TextFieldDefaults.colors(
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
            ),
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrect = false,
                imeAction = ImeAction.Search,
            ),
            keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
        )
        if (query.isNotBlank() && totalCount > 0) {
            Text(
                text = "${Fmt.count(matchCount)} of ${Fmt.count(totalCount)}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, top = 4.dp),
            )
        }
    }
}

/**
 * A refresh failed but older episodes are still here: say so quietly.
 * Transient connectivity errors get a single compact row with only "Retry";
 * persistent feed/server errors offer both "Pause updates" and "Retry".
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ErrorBanner(error: ShowErrorUi, onRetry: () -> Unit, onPause: () -> Unit) =
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        if (!error.canPause) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier
                        .weight(1f)
                        .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.ErrorOutline, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        error.bannerText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.width(4.dp))
                TextButton(onClick = onRetry, modifier = Modifier.heightIn(min = 48.dp)) { Text("Retry") }
            }
        } else {
            Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                Row(
                    Modifier.padding(horizontal = 16.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.ErrorOutline, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        error.bannerText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                FlowRow(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                ) {
                    TextButton(
                        onClick = onPause,
                        modifier = Modifier.heightIn(min = 48.dp),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                    ) { Text("Pause updates") }
                    TextButton(onClick = onRetry, modifier = Modifier.heightIn(min = 48.dp)) { Text("Retry") }
                }
            }
        }
    }

@Composable
private fun ShowHeader(
    a: Actions,
    s: ShowDetailState?,
    feedId: String,
    searchOpen: Boolean,
    showBack: Boolean,
    onToggleSearch: () -> Unit,
) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val vm = a.vm
    val selecting = vm.selecting && vm.selectionFeed == feedId
    // Half a Fold gives the title the room: smaller art beside ←, and the same 48 dp row with or without it.
    val half = Split.isHalfPane(maxWidth.value)
    val art = when {
        !showBack -> 48.dp
        half -> 40.dp
        else -> 56.dp
    }
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().padding(start = if (showBack) 4.dp else 16.dp, end = 4.dp, top = 4.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showBack) IconButton(onClick = { if (searchOpen && !selecting) onToggleSearch() else vm.back() }) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back")
        }
        if (s != null) Artwork(s.feed.imageUrl, s.feed.title, Modifier.size(art))
        Spacer(Modifier.width(if (showBack && half) 10.dp else 12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                s?.feed?.title ?: "", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            val line = when {
                selecting -> "${vm.selected.size} selected"
                s != null -> listOf(
                    Fmt.cadenceLine(s.feed, autoRefresh = s.effectivePrefs.autoRefresh),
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
            TextButton(enabled = s.episodesLoaded, onClick = { vm.selectAll(feedId, s.episodes.map { it.id }) }) { Text("All") }
        } else {
            IconButton(onClick = onToggleSearch) {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = if (searchOpen) "Close episode search" else "Search episodes",
                    tint = if (searchOpen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                )
            }
            IconButton(onClick = { a.showSettings(feedId) }) { Icon(Icons.Rounded.Tune, "Show and episode display settings") }
        }
    }
}

/** Replaces the player deck and download strip while selecting. The dock in Root.kt owns the navigation bar inset. */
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
            Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            BarAction(Icons.Rounded.Close, "Cancel") { vm.clearSelection() }
            BarAction(Icons.Rounded.Download, "Download") {
                val todo = chosen.filter { it.downloadState != DownloadState.DOWNLOADED }.map { it.feedId to it.id }
                if (todo.size > 5) vm.overlay = Overlay.ConfirmDownload(feedId, todo, all = false)
                else if (todo.isNotEmpty()) { a.c.enqueueDownloads(todo); a.snack(if (todo.size == 1) "Downloading 1 episode" else "Downloading ${todo.size} episodes") }
                vm.clearSelection()
            }
            BarAction(if (allPlayed) Icons.Rounded.RemoveDone else Icons.Rounded.DoneAll, if (allPlayed) "Unplayed" else "Played") {
                a.markPlayedBatch(pairs, !allPlayed)
                vm.clearSelection()
            }
            BarAction(Icons.Rounded.Downloading, "All", enabled = state?.episodesLoaded == true) {
                val todo = eps.filter { it.downloadState != DownloadState.DOWNLOADED }.map { it.feedId to it.id }
                vm.overlay = Overlay.ConfirmDownload(feedId, todo, all = true)
            }
        }
    }
}

@Composable
private fun BarAction(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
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
