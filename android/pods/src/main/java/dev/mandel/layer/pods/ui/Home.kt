package dev.mandel.layer.pods.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.HomeState
import dev.mandel.layer.pods.model.SearchFilter
import dev.mandel.layer.pods.model.SearchResults
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce

/** Wall-clock now, ticking once a minute (relative times, suggestions). */
@Composable
fun rememberMinute(): Long {
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(60_000 - value % 60_000)
        }
    }
    return now
}

@OptIn(ExperimentalMaterial3Api::class, FlowPreview::class)
@Composable
fun HomeScreen(a: Actions, bottom: PaddingValues) {
    val vm = a.vm
    val home by a.c.homeState.collectAsState()
    val playback by a.c.playbackState.collectAsState()
    val now = rememberMinute()

    Column(Modifier.fillMaxSize()) {
        PillSearch(
            query = vm.query, count = home.totalFeedCount.takeIf { it > 0 } ?: home.feeds.size,
            refreshing = home.refresh.active, modifier = Modifier.statusBarsPadding(),
            onFocus = { vm.searchFocused = it }, onRefresh = { a.tick(); a.c.refreshAll(expedited = true) },
            onChange = vm::updateQuery,
        )
        ActivityHairline(home)
        homeStatus(home, now)?.let { StatusLine(it) }
        if (vm.searchFocused || vm.searching) FilterChips(vm)

        if (vm.searching) {
            val results by remember { a.c.observeSearch(vm.queryFlow.debounce(120), vm.filterFlow) }.collectAsState(SearchResults())
            SearchList(a, results, home, now, bottom)
            return@Column
        }

        val listState = rememberLazyListState()
        // Lazy lists keep the first visible *key* in place, so a reorder (a new release, a listen,
        // the "now" rows appearing) would scroll a user who was at the top down. Stay pinned there.
        val head = home.nowPicks.firstOrNull()?.episode?.mediaId to home.feeds.firstOrNull()?.id
        LaunchedEffect(head) {
            if (listState.firstVisibleItemIndex <= 3 && !listState.isScrollInProgress) listState.scrollToItem(0)
        }
        PullToRefreshBox(isRefreshing = false, onRefresh = { a.tick(); a.c.refreshAll(expedited = true) }) {
            LazyColumn(state = listState, contentPadding = bottom, modifier = Modifier.fillMaxSize()) {
                if (home.feeds.isEmpty()) {
                    item(key = "welcome") { Welcome(a, home) }
                } else {
                    if (!home.sync.granted && home.sync.available) item(key = "access") { AccessCard(a) }
                    if (home.nowPicks.isNotEmpty()) {
                        items(home.nowPicks.take(3), key = { "now-" + it.episode.mediaId }) { p ->
                            val ep = p.episode
                            val current = playback.episode?.let { it.id == ep.id && it.feedId == ep.feedId } == true
                            TwoLineRow(
                                title = ep.title, subtitle = Fmt.nowReason(p, now), tinted = true,
                                description = "${ep.title}, ${Fmt.nowReason(p, now)}",
                                onClick = { a.play(ep) }, onLongClick = { a.episodeSheet(ep, fromShow = false) },
                                onClickLabel = if (current && playback.isPlaying) "Pause" else "Play",
                                modifier = Modifier.animateItem(),
                                leading = { m -> Artwork(ep.imageUrl, p.feed.title, m, fallbackUrl = p.feed.imageUrl) },
                            ) {
                                PlayRing(if (current) playback.positionFraction() else ep.progressFraction, playing = current && playback.isPlaying)
                            }
                        }
                        item(key = "divider") { HorizontalDivider() }
                    }
                    items(home.feeds, key = { "f-" + it.id }) { f ->
                        ShowRow(a, f, now, Modifier.animateItem())
                    }
                    item(key = "footer") { Footer(a, home) }
                }
            }
        }
    }
}

private fun dev.mandel.layer.pods.model.PlaybackStateUi.positionFraction(): Float =
    if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

/** Refresh first (it's what the user asked for), then downloads. */
@Composable
private fun ActivityHairline(home: HomeState) {
    val r = home.refresh
    val d = home.download
    when {
        r.active -> Hairline(true, if (r.total > 0) r.fraction else null)
        d.activeCount > 0 -> Hairline(true, d.overallFraction.takeIf { it > 0f })
        else -> Hairline(false, null)
    }
}

/** Only when something is wrong. */
private fun homeStatus(home: HomeState, now: Long): String? {
    val s = home.sync
    return when {
        s.granted && s.stale -> "Offline · last synced " + (if (s.lastOkAt == 0L) "never" else Fmt.ago(s.lastOkAt, now) + " ago").replace("now ago", "just now")
        !home.refresh.active && home.refresh.lastError != null -> "Couldn't refresh · " + home.refresh.lastError
        else -> null
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilterChips(vm: UiModel) {
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((f, label) in listOf(SearchFilter.DOWNLOADED to "Downloaded", SearchFilter.IN_PROGRESS to "In progress", SearchFilter.PLAYED to "Played")) {
            FilterChip(selected = f in vm.filters, onClick = { vm.toggleFilter(f) }, label = { Text(label) })
        }
    }
}

@Composable
fun ShowRow(a: Actions, f: Feed, now: Long, modifier: Modifier = Modifier) {
    val sub = Fmt.showSubtitle(f, now)
    TwoLineRow(
        title = f.title, subtitle = sub, modifier = modifier,
        description = f.title + (if (f.unplayedCount > 0) ", ${f.unplayedCount} unplayed" else "") + ", $sub",
        onClick = { a.openShow(f.id) }, onLongClick = { a.tick(); a.showSettings(f.id) }, onClickLabel = "Open",
        leading = { m -> Artwork(f.imageUrl, f.title, m) },
    ) { UnplayedBadge(f.unplayedCount) }
}

/** Fixed width so titles line up whether or not a show has anything new. */
@Composable
fun UnplayedBadge(n: Int) {
    Box(Modifier.width(36.dp), contentAlignment = Alignment.CenterEnd) {
        if (n > 0) Text(
            if (n > 99) "99+" else n.toString(),
            style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSecondaryContainer, maxLines = 1, textAlign = TextAlign.Center,
            modifier = Modifier.background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(50))
                .padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}

/** Play/pause glyph inside a progress ring: how far in, and what a tap does. */
@Composable
fun PlayRing(fraction: Float, playing: Boolean, size: androidx.compose.ui.unit.Dp = 36.dp) {
    val track = MaterialTheme.colorScheme.outlineVariant
    val fill = MaterialTheme.colorScheme.primary
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val w = 2.5.dp.toPx()
            val inset = w / 2
            val arcSize = Size(this.size.width - w, this.size.height - w)
            drawArc(track, 0f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(w))
            if (fraction > 0f) drawArc(fill, -90f, 360f * fraction.coerceIn(0f, 1f), false, Offset(inset, inset), arcSize, style = Stroke(w, cap = StrokeCap.Round))
        }
        Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, null, Modifier.size(size * 0.55f), tint = fill)
    }
}

@Composable
private fun Footer(a: Actions, home: HomeState) = Row(Modifier.padding(horizontal = 8.dp, vertical = 8.dp)) {
    if (home.archivedCount > 0) TextButton(onClick = { a.vm.open(Screen.Archived) }) { Text("Archived (${home.archivedCount})") }
    TextButton(onClick = { a.vm.overlay = Overlay.AppSettings }) { Text("Settings") }
    TextButton(onClick = { a.act.openTrash() }) { Text("Trash") }
}

/** First run: no shows yet. One tap brings AntennaPod's over through Layer. */
@Composable
private fun Welcome(a: Actions, home: HomeState) = Column(Modifier.fillMaxWidth().padding(24.dp)) {
    Text("Your shows, without the ads", style = MaterialTheme.typography.titleLarge)
    Spacer(Modifier.height(8.dp))
    Text(
        if (home.sync.available) "Pods shares your AntennaPod subscriptions, positions and queue through Layer, so either app picks up where the other left off."
        else "Layer isn't on this phone. Import an OPML export (or feeds.tsv), or add a show by its feed address.",
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(16.dp))
    if (home.sync.available && !home.sync.granted) {
        FilledTonalButton(onClick = { a.act.requestLayer() }, modifier = Modifier.fillMaxWidth()) { Text("Use my AntennaPod shows") }
        Spacer(Modifier.height(8.dp))
    }
    if (home.sync.granted) {
        Text("Waiting for your shows to arrive from Layer…", style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(8.dp))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { a.act.startOpmlImport() }) { Text("Import OPML") }
        OutlinedButton(onClick = { a.vm.overlay = Overlay.AddByUrl }) { Text("Add by URL") }
    }
}

/** Shows are here (imported) but positions don't sync yet. */
@Composable
private fun AccessCard(a: Actions) = OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
    Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "Sync positions and queue with AntennaPod", style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = { a.act.requestLayer() }) { Text("Allow") }
    }
}

@Composable
private fun SearchList(a: Actions, r: SearchResults, home: HomeState, now: Long, bottom: PaddingValues) {
    val feedsById = remember(home.feeds) { home.feeds.associateBy { it.id } }
    val playback by a.c.playbackState.collectAsState()
    LazyColumn(contentPadding = bottom, modifier = Modifier.fillMaxSize().imePadding()) {
        if (r.feeds.isEmpty() && r.episodes.isEmpty() && (r.query == a.vm.query.trim() || r.query == a.vm.query)) {
            item { Notice("No matches", if (a.vm.query.isBlank()) "No episodes match these filters" else "Nothing matches \"${a.vm.query}\"") }
        }
        items(r.feeds, key = { "sf-" + it.id }) { f -> ShowRow(a, f, now) }
        if (r.episodes.isNotEmpty()) {
            item(key = "eps") {
                Text(
                    "Episodes", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
                )
            }
            items(r.episodes, key = { "se-" + it.mediaId }) { ep ->
                val feed = feedsById[ep.feedId]
                val current = playback.episode?.let { it.id == ep.id && it.feedId == ep.feedId } == true
                EpisodeRow(
                    a, ep, feed?.imageUrl, feed?.title ?: ep.showTitle, now, current, playback.isPlaying,
                    subtitle = listOf(feed?.title ?: ep.showTitle, Fmt.episodeMeta(ep, now)).filter { it.isNotBlank() }.joinToString(" · "),
                    selecting = false, selected = false, onSelect = null, fromShow = false,
                )
            }
        }
    }
}

/** One episode: on a show page, in search, in the archive. Tap plays; long-press is the action sheet. */
@Composable
fun EpisodeRow(
    a: Actions, ep: Episode, feedArt: String?, showTitle: String, now: Long,
    current: Boolean, playing: Boolean,
    subtitle: String = Fmt.episodeMeta(ep, now),
    selecting: Boolean, selected: Boolean, onSelect: (() -> Unit)?, fromShow: Boolean,
    modifier: Modifier = Modifier,
) {
    TwoLineRow(
        title = ep.title, subtitle = subtitle, modifier = modifier,
        tinted = selected, dim = ep.played && !current,
        description = "${ep.title}, $subtitle",
        onClick = {
            when {
                selecting && onSelect != null -> onSelect()
                current -> a.vm.overlay = Overlay.Player
                else -> a.play(ep)
            }
        },
        onLongClick = { a.episodeSheet(ep, fromShow) },
        onClickLabel = if (selecting) "Select" else if (current) "Open player" else "Play",
        leading = { m -> SelectableArt(ep.imageUrl, feedArt, showTitle, selected, selecting, m, onSelect) },
    ) {
        when (ep.downloadState) {
            DownloadState.DOWNLOADING, DownloadState.QUEUED -> Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
                androidx.compose.material3.CircularProgressIndicator(
                    progress = { ep.downloadProgress }, modifier = Modifier.size(16.dp), strokeWidth = 2.dp,
                )
            }
            DownloadState.DOWNLOADED -> Icon(
                Icons.Filled.DownloadDone, "Downloaded", Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            else -> {}
        }
        Spacer(Modifier.width(8.dp))
        PlayRing(ep.progressFraction, playing = current && playing)
    }
}

/** Art that turns into a check when selected; tapping the art starts selecting. */
@Composable
private fun SelectableArt(
    url: String?, fallback: String?, title: String, selected: Boolean, selecting: Boolean,
    modifier: Modifier, onSelect: (() -> Unit)?,
) {
    val m = if (onSelect != null) modifier.clip(ArtShape).clickable(onClickLabel = "Select", onClick = onSelect) else modifier
    Box(m) {
        Artwork(url, title, Modifier.fillMaxSize(), fallbackUrl = fallback)
        if (selected) Box(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.78f), ArtShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.Check, "Selected", tint = MaterialTheme.colorScheme.onPrimary)
        } else if (selecting) Box(
            Modifier.padding(4.dp).size(16.dp).align(Alignment.TopStart)
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.6f), CircleShape)
                .border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape),
        )
    }
}

/** Archived shows: out of the main list, still synced; long-press or tap restores. */
@Composable
fun ArchivedScreen(a: Actions, bottom: PaddingValues) {
    val archived by a.c.archivedFeeds.collectAsState()
    val now = rememberMinute()
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.statusBarsPadding().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { a.vm.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text("Archived", style = MaterialTheme.typography.titleLarge)
        }
        if (archived.isEmpty()) Notice("Nothing archived", "Archive a show from its settings to tuck it away here.")
        LazyColumn(contentPadding = bottom) {
            items(archived, key = { it.id }) { f ->
                TwoLineRow(
                    title = f.title, subtitle = Fmt.showSubtitle(f, now),
                    onClick = { a.openShow(f.id) }, onLongClick = { a.showSettings(f.id) },
                    leading = { m -> Artwork(f.imageUrl, f.title, m) },
                ) {
                    TextButton(onClick = {
                        a.c.setFeedArchived(f.id, false)
                        a.snack("Restored ${f.title}")
                    }) { Text("Restore") }
                }
            }
        }
    }
}
