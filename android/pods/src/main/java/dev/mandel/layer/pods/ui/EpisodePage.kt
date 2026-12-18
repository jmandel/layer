package dev.mandel.layer.pods.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mandel.layer.pods.art.ArtworkCache
import dev.mandel.layer.pods.model.Chapter
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.EpisodeDetailState
import dev.mandel.layer.pods.model.PlaybackStateUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** What the page has to draw: still loading, gone (unsubscribed, pruned), or the episode. */
private sealed interface Load {
    data object Loading : Load
    data object Missing : Load
    data class Ready(val s: EpisodeDetailState) : Load
}

/**
 * One episode, everything about it: show (tap to go there), art, the full
 * title, every fact, one row of actions with ▶/⏸ first (left thumb), chapters
 * (tap to play from there) and the full show notes with live links (and
 * timestamps that seek). Rows open this page; only explicit ▶ buttons play.
 */
@Composable
fun EpisodeScreen(a: Actions, feedId: String, episodeId: String, bottom: PaddingValues) {
    // Seed synchronously from memory so Frame 0 already draws art, title, metadata & summary (zero null flash).
    val initial = remember(feedId, episodeId) {
        a.c.peekEpisode(feedId, episodeId)?.let { Load.Ready(it) } ?: Load.Loading
    }
    val load by remember(feedId, episodeId) {
        a.c.observeEpisode(feedId, episodeId).map { s -> if (s == null) Load.Missing else Load.Ready(s) }
    }.collectAsState(initial)
    // Play state comes from the same flow as the bottom bar, so the page and the bar flip in the same frame.
    val playback by a.c.playbackState.collectAsState()

    Column(Modifier.fillMaxSize()) {
        val ready = load as? Load.Ready
        TopBar(a, feedId, ready?.s)
        when (val l = load) {
            Load.Loading -> PaneState("Loading episode…", "", Modifier.fillMaxSize(), spinner = true)
            Load.Missing -> PaneState(
                "Episode not found", "It may have left the feed or the show was removed.", Modifier.fillMaxSize(),
                action = "Go to show", onAction = { a.openShowFromEpisode(feedId) },
            )
            is Load.Ready -> Body(a, l.s, playback, bottom)
        }
    }
}

@Composable
private fun TopBar(a: Actions, feedId: String, s: EpisodeDetailState?) {
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { a.vm.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        val title = s?.feed?.title?.takeIf { it.isNotBlank() } ?: s?.episode?.showTitle.orEmpty()
        Row(
            Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                .clickable(onClickLabel = "Open show", role = Role.Button) { a.openShowFromEpisode(feedId) }
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (s != null) {
                Artwork(s.feed.imageUrl, title, Modifier.size(32.dp))
                Spacer(Modifier.width(10.dp))
            }
            Text(
                title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun Body(a: Actions, s: EpisodeDetailState, playback: PlaybackStateUi, bottom: PaddingValues) {
    val ep = s.episode
    val current = playback.episode?.let { it.id == ep.id && it.feedId == ep.feedId } == true
    val loading = current && Fmt.loading(playback)
    // ⏸ from the moment Play is tapped (connecting counts), ▶ from the moment Pause is.
    val playing = current && (playback.isPlaying || playback.isLoading)
    val listState = rememberLazyListState()
    LazyColumn(state = listState, contentPadding = bottom, modifier = Modifier.fillMaxSize()) {
        item(key = "head") { Header(s) }
        item(key = "progress") { Progress(ep, current, playback) }
        item(key = "actions") { ActionRow(a, ep, current, playing, loading, if (loading) Fmt.miniSubtitle(playback, 0L, 0L) else null) }
        if (s.chapters.isNotEmpty()) {
            item(key = "ch-label") { SectionTitle("Chapters", "${s.chapters.size}") }
            // Feeds repeat chapter titles and times; the index is the only unique key.
            itemsIndexed(s.chapters, key = { i, _ -> "ch-$i" }) { _, ch ->
                val here = current && playback.chapters.isNotEmpty() && s.chapters.lastOrNull { it.startMs <= playback.positionMs } == ch
                ChapterRow(ch, here) { playChapter(a, ep, ch, current, playing) }
            }
        }
        item(key = "notes-label") { SectionTitle("Show notes") }
        item(key = "notes") { ShowNotes(a, s, current, playing) }
    }
}

/** Art beside the full title and every fact; the art grows on the unfolded screen. */
@Composable
private fun Header(s: EpisodeDetailState) {
    val ep = s.episode
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        val art = if (maxWidth >= 560.dp) 168.dp else 112.dp
        Row(verticalAlignment = Alignment.Top) {
            Artwork(
                ep.imageUrl, s.feed.title.ifBlank { ep.showTitle }, Modifier.size(art), RoundedCornerShape(14.dp),
                fallbackUrl = s.feed.imageUrl, size = ArtworkCache.LARGE,
            )
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(ep.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
                Spacer(Modifier.height(6.dp))
                Text(
                    Fmt.episodeDetailMeta(ep).joinToString(" · "), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** How far in, only once started (live for the episode that's playing). */
@Composable
private fun Progress(ep: Episode, current: Boolean, p: PlaybackStateUi) {
    val dur = if (current && p.durationMs > 0) p.durationMs else ep.effectiveDurationMs
    val pos = if (current) rememberLivePosition(p).value else ep.positionMs
    if (dur <= 0 || pos <= 0 || ep.played && !current) return
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        LinearProgressIndicator(
            progress = { (pos.toFloat() / dur).coerceIn(0f, 1f) }, modifier = Modifier.weight(1f).height(4.dp).clip(CircleShape),
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        )
        Spacer(Modifier.width(12.dp))
        Text(Fmt.words(dur - pos) + " left", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * ▶/⏸ first and widest (left thumb), then download state and played, each a
 * 48 dp target with its label. While a play is in flight a ring spins round
 * the glyph and the live status shows underneath.
 */
@Composable
private fun ActionRow(a: Actions, ep: Episode, current: Boolean, playing: Boolean, loading: Boolean, status: String?) {
    val pair = listOf(ep.feedId to ep.id)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = { a.play(ep) }, modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                contentPadding = PaddingValues(start = 16.dp, end = 20.dp),
            ) {
                Box(Modifier.size(30.dp), contentAlignment = Alignment.Center) {
                    if (loading) CircularProgressIndicator(Modifier.size(30.dp), color = MaterialTheme.colorScheme.onPrimary, strokeWidth = 2.dp)
                    Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, null, Modifier.size(if (loading) 18.dp else 26.dp))
                }
                Spacer(Modifier.width(8.dp))
                val label = Fmt.playLabel(ep, current, playing)
                val extra = if (!playing && ep.isInProgress) Fmt.left(ep) else if (!playing && !current) Fmt.words(ep.effectiveDurationMs) else ""
                Text(listOf(label, extra).filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(8.dp))
            DownloadAction(a, ep, pair)
            if (ep.played) ActionTile(Icons.Filled.RadioButtonUnchecked, "Unplayed") { a.markPlayed(ep, false) }
            else ActionTile(Icons.Filled.CheckCircle, "Played") { a.markPlayed(ep, true) }
        }
        Text(
            status.orEmpty(), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, maxLines = 1,
            modifier = Modifier.padding(start = 4.dp, top = 4.dp).height(20.dp).semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

/** Download → progress (tap cancels) → Keep (Smart Cache copy) / Delete. */
@Composable
private fun DownloadAction(a: Actions, ep: Episode, pair: List<Pair<String, String>>) {
    when {
        ep.downloadState == DownloadState.DOWNLOADING || ep.downloadState == DownloadState.QUEUED ->
            ActionTile(Icons.Filled.Close, if (ep.downloadState == DownloadState.QUEUED) "Waiting" else Fmt.percent(ep.downloadProgress), "Cancel download",
                progress = if (ep.downloadState == DownloadState.DOWNLOADING) ep.downloadProgress else null) {
                a.cancelDownload(ep)
            }
        ep.isAutoCached -> {
            ActionTile(Icons.Filled.PushPin, "Keep", "Keep download, Smart Cache won't remove it") { a.pin(ep) }
            ActionTile(Icons.Filled.Delete, "Remove", "Remove from cache") { a.deleteDownload(ep) }
        }
        ep.downloadState == DownloadState.DOWNLOADED ->
            ActionTile(Icons.Filled.Delete, "Delete", "Delete download") { a.deleteDownload(ep) }
        ep.downloadState == DownloadState.FAILED ->
            ActionTile(Icons.Filled.Refresh, "Retry", "Retry download") {
                a.tick(); a.c.enqueueDownloads(pair); a.snack("Retrying download")
            }
        else -> ActionTile(Icons.Filled.Download, if (ep.fileSizeBytes > 0) Fmt.bytes(ep.fileSizeBytes) else "Download", "Download") {
            a.tick(); a.c.enqueueDownloads(pair); a.snack("Downloading…")
        }
    }
}

/** An icon in a tonal disc over a short label: 64 dp wide, comfortably over 48 dp tall. */
@Composable
private fun ActionTile(icon: ImageVector, label: String, description: String = label, progress: Float? = null, onClick: () -> Unit) {
    Column(
        Modifier.widthIn(min = 64.dp).heightIn(min = 56.dp).clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
            .padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
            if (progress != null) CircularProgressIndicator(progress = { progress }, modifier = Modifier.size(36.dp), strokeWidth = 2.dp)
            Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
        }
        Spacer(Modifier.height(2.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
private fun SectionTitle(title: String, detail: String? = null) {
    HorizontalDivider(Modifier.padding(top = 8.dp))
    Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp).semantics(mergeDescendants = true) { heading() }) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        if (detail != null) Text(" · $detail", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ChapterRow(ch: Chapter, here: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .background(if (here) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .clickable(onClickLabel = "Play from here", onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            Fmt.clock(ch.startMs), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.widthIn(min = 64.dp),
        )
        Text(
            ch.title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f),
            fontWeight = if (here) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

/** Chapters and note timestamps: jump there, playing (this episode, or start it there). */
private fun playChapter(a: Actions, ep: Episode, ch: Chapter, current: Boolean, playing: Boolean) = seekOrPlay(a, ep, ch.startMs, current, playing)

private fun seekOrPlay(a: Actions, ep: Episode, ms: Long, current: Boolean, playing: Boolean) {
    a.tick()
    if (current) {
        a.c.seekTo(ms)
        if (!playing) a.c.togglePlayPause()
    } else a.c.playEpisodeAt(ep.feedId, ep.id, ms)
}

/**
 * The full notes: the feed's HTML (paragraphs, lists, live links), or the
 * plain summary with its web addresses linked. Timestamps ("12:34") seek.
 * Parsed off the main thread, once per text, so opening a long page never janks.
 */
@Composable
private fun ShowNotes(a: Actions, s: EpisodeDetailState, current: Boolean, playing: Boolean) {
    val ep = s.episode
    val linkColor = MaterialTheme.colorScheme.primary
    val styles = remember(linkColor) { TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)) }
    val stamp = remember(linkColor) { TextLinkStyles(SpanStyle(color = linkColor, fontWeight = FontWeight.Medium)) }
    // The latest play state for timestamp taps, without re-parsing the notes when it changes.
    val state = remember { PlayRef() }
    state.current = current; state.playing = playing
    // Frame 0: show plain summary immediately if available (no main-thread HTML parsing), then upgrade in place.
    val initialPlain = remember(ep.mediaId) {
        Snippets.peek(ep.summary)?.takeIf { it.isNotEmpty() }?.let { AnnotatedString(it) }
    }
    val notes by produceState<AnnotatedString?>(initialPlain, s.showNotesHtml, ep.summary, styles) {
        val parsed = withContext(Dispatchers.Default) {
            buildNotes(s.showNotesHtml, ep.summary, styles, stamp) { ms -> seekOrPlay(a, ep, ms, state.current, state.playing) }
        }
        value = parsed
    }
    val text = notes
    when {
        text == null -> Spacer(Modifier.height(48.dp))
        text.isEmpty() -> Text(
            "This episode has no show notes.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        else -> Text(
            text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
        )
    }
}

private class PlayRef { var current = false; var playing = false }

private fun buildNotes(
    html: String, summary: String, links: TextLinkStyles, stamps: TextLinkStyles, onStamp: (Long) -> Unit,
): AnnotatedString {
    val base: AnnotatedString = when {
        html.isNotBlank() && html.indexOf('<') >= 0 -> tidy(AnnotatedString.fromHtml(html, links))
        else -> {
            val plain = html.ifBlank { summary }.trim()
            buildAnnotatedString {
                append(plain)
                for (l in Fmt.links(plain)) addLink(LinkAnnotation.Url(l.url, links), l.start, l.end)
            }
        }
    }
    if (base.isEmpty()) return base
    val ts = Fmt.timestamps(base.text).filter { t -> base.getLinkAnnotations(t.start, t.end).isEmpty() }
    if (ts.isEmpty()) return base
    return buildAnnotatedString {
        append(base)
        for (t in ts) addLink(LinkAnnotation.Clickable("t${t.ms}", stamps) { onStamp(t.ms) }, t.start, t.end)
    }
}

/** Drops image placeholders, collapses blank-line runs and trims, keeping every link and style. */
private fun tidy(s: AnnotatedString): AnnotatedString {
    val keep = Fmt.tidyRanges(s.text)
    if (keep.size == 1 && keep[0].first == 0 && keep[0].last == s.length - 1) return s
    return buildAnnotatedString { for (r in keep) append(s.subSequence(r.first, r.last + 1)) }
}
