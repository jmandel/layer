package dev.mandel.layer.pods.ui

import androidx.annotation.DrawableRes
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import dev.mandel.layer.pods.model.EpisodeTranscriptUi
import dev.mandel.layer.pods.model.TranscriptTimelineItem
import dev.mandel.layer.pods.transcript.TranscriptTimeline
import kotlinx.coroutines.launch
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mandel.layer.pods.art.ArtworkCache
import dev.mandel.layer.pods.model.Chapter
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.EpisodeDetailState
import dev.mandel.layer.pods.model.PlaybackStateUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** What the page has to draw: still loading, gone (unsubscribed, pruned), or the episode. */
private sealed interface Load {
    data object Loading : Load
    data object Missing : Load
    data class Ready(val s: EpisodeDetailState) : Load
}

/**
 * One episode, everything about it: show (tap to go there), art and the full
 * title (tap either to play/pause), every fact, one row of actions with ▶/⏸
 * first (left thumb), chapters (tap to play from there) and the full show notes
 * with live links (and timestamps that seek). Rows open this page; on a list
 * only explicit ▶ buttons play.
 *
 * [beside] is the left half when unfolded. Next to Home there's no ← (the list
 * is right there), only the show to tap; next to its own show, whose header
 * already says all of that, the page starts straight with the episode.
 */
@Composable
fun EpisodeScreen(a: Actions, feedId: String, episodeId: String, bottom: PaddingValues, beside: Screen? = null) {
    // Seed synchronously from memory so Frame 0 already draws art, title, metadata & summary (zero null flash).
    val initial = remember(feedId, episodeId) {
        a.c.peekEpisode(feedId, episodeId)?.let { Load.Ready(it) } ?: Load.Loading
    }
    val load by remember(feedId, episodeId) {
        a.c.observeEpisode(feedId, episodeId).map { s -> if (s == null) Load.Missing else Load.Ready(s) }
    }.collectAsState(initial)
    // Play state comes from the same flow as the bottom bar, so the page and the bar flip in the same frame.
    val playback by a.c.playbackState.collectAsState()
    val listState = rememberLazyListState()
    val showBar = beside !is Screen.Show
    // The show bar scrolls away with the page (§13) and comes back on the way up.
    val chrome = rememberScrollAwayChrome(pinned = false, list = listState.scrollPosition())

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        val ready = load as? Load.Ready
        ScrollAwayLayout(
            chrome, Modifier.fillMaxWidth().weight(1f),
            header = { if (showBar) TopBar(a, feedId, episodeId, ready?.s, showBack = beside == null) },
        ) { top ->
            when (val l = load) {
                Load.Loading -> PaneState("Loading episode…", "", Modifier.fillMaxSize().padding(top = top), spinner = true)
                Load.Missing -> PaneState(
                    "Episode not found", "It may have left the feed or the show was removed.", Modifier.fillMaxSize().padding(top = top),
                    // Unfolded there's no page worth keeping on the right, so the show itself takes its place.
                    action = "Go to show", onAction = { if (beside == null) a.openShowFromEpisode(feedId, episodeId) else a.openShow(feedId) },
                )
                is Load.Ready -> key(l.s.episode.mediaId) {
                    Body(a, l.s, playback, PaddingValues(top = top, bottom = bottom.calculateBottomPadding()), listState, starInHeader = !showBar)
                }
            }
        }
    }
}

@Composable
private fun TopBar(a: Actions, feedId: String, episodeId: String, s: EpisodeDetailState?, showBack: Boolean) {
    Row(
        // Without ←, the show's art (6 dp inside its tap target) lines up with the 16 dp content below; so does the star (12 dp inside its own).
        Modifier.fillMaxWidth().padding(start = if (showBack) 4.dp else 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showBack) IconButton(onClick = { a.vm.back() }) { PodsIcon(PodsIcons.ArrowBack, "Back") }
        val title = s?.feed?.title?.takeIf { it.isNotBlank() } ?: s?.episode?.showTitle.orEmpty()
        Row(
            Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                .clickable(onClickLabel = "Open show", role = Role.Button) { a.openShowFromEpisode(feedId, episodeId) }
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
        if (s != null) StarButton(a, s.episode)
    }
}

/** The episode's star, on or off; the glyph is the state and the description is what a tap does. */
@Composable
private fun StarButton(a: Actions, ep: Episode) = IconButton(
    onClick = { a.tick(); a.c.toggleStar(ep.feedId, ep.id) }, modifier = Modifier.size(48.dp),
) {
    PodsIcon(
        if (ep.starred) PodsIcons.StarFilled else PodsIcons.StarOutline,
        if (ep.starred) "Unstar episode" else "Star episode",
        tint = if (ep.starred) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * Header, progress, actions, then Notes · Chapters · Transcript. The transcript reader lives
 * in the same list, so the whole page scrolls as one canvas; its state ([TranscriptReaderState])
 * and the chosen tab belong to this episode.
 */
@Composable
private fun Body(
    a: Actions, s: EpisodeDetailState, playback: PlaybackStateUi, padding: PaddingValues, listState: LazyListState, starInHeader: Boolean,
) {
    val ep = s.episode
    val current = playback.episode?.let { it.id == ep.id && it.feedId == ep.feedId } == true
    // ⏸ from the moment Play is tapped (connecting counts), ▶ from the moment Pause is.
    val playing = current && (playback.isPlaying || playback.isLoading)
    // Ran to the end: still loaded, but a tap starts over, so the buttons say Replay.
    val resumable = current && !Fmt.ended(playback)
    val onPlayPause = { a.play(ep) }
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current

    // Transcript state is its own narrow flow; null until the first emission (never assert absence early, §2).
    val transcript by remember(ep.mediaId) { a.c.observeEpisodeTranscript(ep.feedId, ep.id) }
        .collectAsState(initial = null as EpisodeTranscriptUi?)
    SideEffect { a.vm.transcriptStatus = transcript?.status?.wire }
    val tabs = remember(s.chapters.isNotEmpty()) {
        if (s.chapters.isNotEmpty()) DetailTab.entries.toList() else listOf(DetailTab.NOTES, DetailTab.TRANSCRIPT)
    }
    var tabName by rememberSaveable(ep.mediaId) { mutableStateOf(DetailTab.NOTES.name) }
    val tab = DetailTab.valueOf(tabName).takeIf { it in tabs } ?: DetailTab.NOTES
    val reader = remember(ep.mediaId) { TranscriptReaderState() }

    val t = transcript
    val items = t?.items.orEmpty()
    val index = remember(items) { timelineIndex(items) }
    val paragraphs = remember(items) { items.mapNotNull { (it as? TranscriptTimelineItem.Paragraph)?.paragraph } }
    val timed = t != null && t.timed && t.timingReliable
    val rawPos = if (current) playback.rawPositionMs else -1L
    val active = remember(paragraphs, rawPos, timed) {
        if (!timed || rawPos < 0) null else TranscriptTimeline.findActiveCue(paragraphs, rawPos)
    }
    val matches by produceState(emptyList<dev.mandel.layer.pods.transcript.TranscriptSearchMatch>(), paragraphs, reader.query) {
        val q = reader.query
        value = if (q.isBlank()) emptyList() else withContext(Dispatchers.Default) { searchTranscript(paragraphs, q) }
    }

    fun revealItem(i: Int) {
        // Timeline items are the last ones before the footer, so their page index follows from the total.
        val total = listState.layoutInfo.totalItemsCount
        val target = total - TRANSCRIPT_TRAILING_ITEMS - items.size + i
        if (target in 0 until total) scope.launch { listState.animateScrollToItem(target) }
    }
    // A new query lands on its first match.
    LaunchedEffect(matches) { matches.firstOrNull()?.let { if (reader.matchIndex == 0) revealItem(index.second[it.paragraphIndex]) } }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // From ~480 dp (open Fold, landscape) timestamps move into a left gutter; one comfortable text column either way.
        val wide = maxWidth >= 480.dp
        LazyColumn(state = listState, contentPadding = padding, modifier = Modifier.fillMaxSize()) {
            item(key = "head") {
                Header(s, resumable, playing, onPlayPause, star = if (starInHeader) ({ StarButton(a, ep) }) else null)
            }
            item(key = "progress") { Progress(ep, current, playback) }
            item(key = "actions") { ActionRow(a, ep, resumable, playing, onPlayPause) }
            item(key = "tabs") {
                DetailTabs(
                    tabs, tab, transcribing = t?.status?.isActive == true, chapterCount = s.chapters.size,
                ) { if (it != tab) { a.tick(); tabName = it.name } }
            }
            when (tab) {
                DetailTab.NOTES -> item(key = "notes") { ShowNotes(a, s, current, playing) }
                DetailTab.CHAPTERS -> itemsIndexed(s.chapters, key = { i, _ -> "ch-$i" }) { _, ch ->
                    // Feeds repeat chapter titles and times; the index is the only unique key.
                    val here = current && playback.chapters.isNotEmpty() && s.chapters.lastOrNull { it.startMs <= playback.positionMs } == ch
                    ChapterRow(ch, here) { playChapter(a, ep, ch, current, playing) }
                }
                DetailTab.TRANSCRIPT -> if (t == null) item(key = "t-loading") { NotesLoading(wait = true, label = "Loading transcript…") }
                else transcriptItems(
                    TranscriptModel(
                        a = a, ep = ep, showTitle = s.feed.title.ifBlank { ep.showTitle }, t = t, reader = reader,
                        paragraphs = paragraphs, paragraphOfItem = index.first, itemOfParagraph = index.second,
                        active = active, matches = matches, wide = wide, current = current, playing = playing,
                        onSeek = { ms -> seekOrPlay(a, ep, ms, current, playing) },
                        onSaveQuote = { body, span ->
                            a.tick()
                            scope.launch {
                                // The write happens off the main thread (§1); Undo removes exactly this quote (§4).
                                val q = withContext(Dispatchers.IO) {
                                    runCatching { a.c.saveQuote(ep.feedId, ep.id, body, span.startMs, span.endMs, span.displayMs) }.getOrNull()
                                }
                                if (q != null) a.snack("Quote saved", "Undo") { a.c.deleteQuote(q.quoteId) }
                                else a.snack("Couldn't save that quote")
                            }
                        },
                        onCopyQuote = { body, displayMs ->
                            a.tick()
                            clipboard.setText(
                                AnnotatedString(
                                    TranscriptTimeline.formatQuoteForClipboard(body, s.feed.title.ifBlank { ep.showTitle }, ep.title, displayMs),
                                ),
                            )
                            a.c.recordQuoteCopy(ep.feedId, ep.id)
                            a.snack("Quote copied")
                        },
                        onCopyTranscript = {
                            a.tick()
                            val full = Fmt.fullTranscript(ep.title, s.feed.title.ifBlank { ep.showTitle }, items, timed = t.timed)
                            // Empty while only the live preview exists; a huge transcript can overflow the clipboard's binder call.
                            if (full.isEmpty()) a.snack("Nothing to copy yet")
                            else runCatching { clipboard.setText(AnnotatedString(full)) }
                                .onSuccess { a.snack("Transcript copied") }
                                .onFailure { a.snack("Couldn't copy the transcript") }
                        },
                        onDeleteQuote = { q ->
                            a.tick()
                            a.c.deleteQuote(q.quoteId)
                            a.snack("Quote deleted", "Undo") { a.c.restoreQuote(q.quoteId) }
                        },
                        onRevealItem = { revealItem(it) },
                        onOpenLayerAi = {
                            val intent = if (t.layerReadiness == dev.mandel.layer.pods.model.TranscriptLayerReadiness.ACCESS_REQUIRED) {
                                a.c.openLayerAiAccessIntent()
                            } else {
                                a.c.openLayerAiSettingsIntent()
                            }
                            runCatching { ctx.startActivity(intent) }
                                .onFailure { a.snack("Couldn't open Layer") }
                        },
                    ),
                )
            }
        }
        // The reader never follows the playhead by itself (§3); this brings it into view on request.
        val activeItem = active?.let { index.second.getOrNull(it.first) }
        val activeKey = activeItem?.let { items.getOrNull(it)?.stableKey }
        val offScreen by remember(activeKey) {
            derivedStateOf { activeKey != null && listState.layoutInfo.visibleItemsInfo.none { it.key == activeKey } }
        }
        androidx.compose.animation.AnimatedVisibility(
            visible = tab == DetailTab.TRANSCRIPT && current && offScreen && !reader.searchOpen,
            enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = padding.calculateBottomPadding() + 12.dp),
        ) {
            JumpToNowPill { if (activeItem != null) { a.tick(); revealItem(activeItem) } }
        }
    }
}

/** Art beside the full title and every fact; tapping the art or title toggles playback. The art grows with the page; on half a Fold it shrinks so the title keeps ~200 dp. */
@Composable
private fun Header(
    s: EpisodeDetailState, current: Boolean, playing: Boolean, onPlayPause: () -> Unit,
    /** Beside its own show the page has no top bar, so the star sits on the facts line. */
    star: (@Composable () -> Unit)? = null,
) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val ep = s.episode
    val half = Split.isHalfPane(maxWidth.value)
    val art = when {
        maxWidth >= 592.dp -> 168.dp
        half -> 92.dp
        else -> 112.dp
    }
    val artShape = RoundedCornerShape(14.dp)
    val action = when {
        playing -> "Pause"
        ep.played && !current -> "Replay"
        else -> "Play"
    }
    Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 4.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            Artwork(
                ep.imageUrl, s.feed.title.ifBlank { ep.showTitle },
                Modifier.padding(top = 4.dp).size(art).clip(artShape)
                    .clickable(role = Role.Button, onClickLabel = action, onClick = onPlayPause)
                    .semantics {
                        contentDescription = "Episode artwork"
                        if (current) stateDescription = if (playing) "Playing" else "Paused"
                    },
                artShape,
                fallbackUrl = s.feed.imageUrl, size = ArtworkCache.LARGE,
            )
            Spacer(Modifier.width(if (half) 6.dp else 10.dp))
            Column(Modifier.weight(1f)) {
                val title = MaterialTheme.typography.titleLarge
                Text(
                    ep.title, style = if (half) title.copy(fontSize = 20.sp, lineHeight = 26.sp) else title,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button, onClickLabel = action, onClick = onPlayPause)
                        .semantics { heading() }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                )
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        Fmt.episodeDetailMeta(ep).joinToString(" · "), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                    )
                    star?.invoke()
                }
            }
        }
    }
}

/** How far in, only once started and until finished (live for the episode that's playing). */
@Composable
private fun Progress(ep: Episode, current: Boolean, p: PlaybackStateUi) {
    val dur = if (current && p.durationMs > 0) p.durationMs else ep.effectiveDurationMs
    val pos = if (current) rememberLivePosition(p).value else ep.positionMs
    if (dur <= 0 || pos <= 0 || pos >= dur || Fmt.playedIdle(ep.played, current, p.isPlaying, Fmt.loading(p))) return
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
 * 48 dp target with its label. Playback loading progress is owned exclusively
 * by the persistent MiniPlayer bar underneath (One Indicator Per Fact).
 * On half a Fold the tiles tighten to 52 dp, and ▶ drops its time when three
 * tiles share the row or the progress line above already says what's left.
 */
@Composable
private fun ActionRow(a: Actions, ep: Episode, current: Boolean, playing: Boolean, onPlayPause: () -> Unit) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val half = Split.isHalfPane(maxWidth.value)
    val tight = half || (ep.isAutoCached && maxWidth < 400.dp)
    val tile = if (tight) 52.dp else 64.dp
    val pair = listOf(ep.feedId to ep.id)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Button(
            onClick = onPlayPause, modifier = Modifier.weight(1f).heightIn(min = 56.dp),
            contentPadding = if (tight) PaddingValues(start = 10.dp, end = 14.dp) else PaddingValues(start = 16.dp, end = 20.dp),
        ) {
            val icon = when {
                playing -> PodsIcons.Pause
                ep.played && !current -> PodsIcons.Replay
                else -> PodsIcons.PlayArrow
            }
            PodsIcon(icon, null, Modifier.size(26.dp))
            Spacer(Modifier.width(if (tight) 6.dp else 8.dp))
            val label = Fmt.playLabel(ep, current, playing)
            val extra = when {
                playing || tight && (ep.isAutoCached || ep.isInProgress) -> ""
                ep.isInProgress -> Fmt.left(ep)
                !current -> Fmt.words(ep.effectiveDurationMs)
                else -> ""
            }
            Text(listOf(label, extra).filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        DownloadAction(a, ep, pair, tile)
        PlayedToggle(ep.played, tile) { a.markPlayed(ep, it) }
    }
}

/**
 * Played as a state, not an inverted command: an empty ring "Mark played" while unplayed, a filled
 * check on a primary disc "Played" once done (matching "Played" in the header meta). Tapping flips it.
 */
@Composable
private fun PlayedToggle(played: Boolean, width: Dp, onChange: (Boolean) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Column(
        Modifier.widthIn(min = maxOf(width, 64.dp)).heightIn(min = 56.dp).clip(RoundedCornerShape(12.dp))
            .toggleable(value = played, role = Role.Switch, onValueChange = onChange)
            .semantics { stateDescription = if (played) "Played" else "Not played" }
            .padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(40.dp).clip(CircleShape).background(if (played) scheme.primary else scheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            PodsIcon(
                if (played) PodsIcons.Check else PodsIcons.RadioButtonUnchecked, null, Modifier.size(22.dp),
                tint = if (played) scheme.onPrimary else scheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(2.dp))
        Text(
            if (played) "Played" else "Mark played", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant,
            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Download → Waiting / Queued / percent (tap cancels) → Keep (Smart Cache copy) / Delete, or Retry. Same ring and icons as the rows. */
@Composable
private fun DownloadAction(a: Actions, ep: Episode, pair: List<Pair<String, String>>, tile: Dp) {
    // Derived, so other downloads' progress never redraws this page.
    val downloads = a.c.downloadsState.collectAsState()
    val queuedLabel by remember(downloads) { derivedStateOf { Fmt.queuedLabel(downloads.value) } }
    when {
        ep.downloadState == DownloadState.DOWNLOADING || ep.downloadState == DownloadState.QUEUED ->
            ActionTile(
                PodsIcons.Close, if (ep.downloadState == DownloadState.QUEUED) queuedLabel else Fmt.percent(ep.downloadProgress), tile, "Cancel download",
                ring = { DownloadRing(ep.downloadState, ep.downloadProgress, Modifier.size(36.dp)) },
            ) { a.cancelDownload(ep) }
        ep.isAutoCached -> {
            ActionTile(PodsIcons.PushPin, "Keep", tile, "Keep download, Smart Cache won't remove it") { a.pin(ep) }
            ActionTile(PodsIcons.Delete, "Remove", tile, "Remove from cache") { a.deleteDownload(ep) }
        }
        ep.downloadState == DownloadState.DOWNLOADED ->
            ActionTile(PodsIcons.Delete, "Delete", tile, "Delete download") { a.deleteDownload(ep) }
        ep.downloadState == DownloadState.FAILED ->
            ActionTile(PodsIcons.Refresh, "Retry", tile, "Retry download", tint = MaterialTheme.colorScheme.error) {
                a.retryDownload(ep)
            }
        else -> ActionTile(PodsIcons.Download, if (ep.fileSizeBytes > 0) Fmt.bytes(ep.fileSizeBytes) else "Download", tile, "Download") {
            a.download(pair)
        }
    }
}

/** An icon in a tonal disc over a short label: at least [width] wide, comfortably over 48 dp tall. */
@Composable
private fun ActionTile(
    @DrawableRes icon: Int, label: String, width: Dp, description: String = label,
    tint: Color = MaterialTheme.colorScheme.onSecondaryContainer,
    /** Drawn round the icon, inside the disc (download progress). */
    ring: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    Column(
        Modifier.widthIn(min = width).heightIn(min = 56.dp).clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
            .padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
            ring?.invoke()
            PodsIcon(icon, null, Modifier.size(22.dp), tint = tint)
        }
        Spacer(Modifier.height(2.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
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

internal fun seekOrPlay(a: Actions, ep: Episode, ms: Long, current: Boolean, playing: Boolean) {
    a.tick()
    if (current) {
        a.c.seekTo(ms)
        if (!playing) a.c.togglePlayPause()
    } else a.c.playEpisodeAt(ep.feedId, ep.id, ms)
}

/** Rendered notes and the exact sources they came from, so an old parse never speaks for new text. */
private class ParsedNotes(val html: String, val summary: String, val text: AnnotatedString)

/**
 * The full notes: the feed's HTML (paragraphs, lists, live links), or the
 * summary (HTML or plain) with its web addresses linked. Timestamps ("12:34") seek.
 * Parsed off the main thread, once per source pair, so opening a long page never janks
 * and never lies "no show notes" while SQLite or a feed refresh is still hydrating.
 */
@Composable
private fun ShowNotes(a: Actions, s: EpisodeDetailState, current: Boolean, playing: Boolean) {
    val ep = s.episode
    val html = s.showNotesHtml
    val summary = ep.summary
    val linkColor = MaterialTheme.colorScheme.primary
    val styles = remember(linkColor) { TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)) }
    val stamp = remember(linkColor) { TextLinkStyles(SpanStyle(color = linkColor, fontWeight = FontWeight.Medium)) }
    // The latest play state for timestamp taps, without re-parsing the notes when it changes.
    val state = remember { PlayRef() }
    state.current = current; state.playing = playing

    val parsed by produceState<ParsedNotes?>(null, html, summary, styles) {
        value = withContext(Dispatchers.Default) {
            ParsedNotes(
                html,
                summary,
                buildNotes(html, summary, styles, stamp) { ms -> seekOrPlay(a, ep, ms, state.current, state.playing) },
            )
        }
    }
    val settled = parsed?.takeIf { it.html == html && it.summary == summary }?.text
    val body = Fmt.showNotesBody(
        html = html,
        summary = summary,
        parsed = settled,
        loaded = s.showNotesLoaded,
        refreshing = s.isFeedRefreshing,
        lastRefreshAt = s.feed.lastRefreshAt,
        canAutoRefresh = s.canAutoRefresh,
        mediaUrl = ep.mediaUrl,
    )
    when (body) {
        ShowNotesBody.CONTENT -> {
            // The last rendered text stays up until its replacement is ready; before any, a bounded plain preview.
            val rendered = settled ?: parsed?.text?.takeIf { it.isNotEmpty() }
            val text = rendered ?: remember(html, summary) {
                AnnotatedString(Fmt.notesPreview(html).ifEmpty { Fmt.notesPreview(summary) })
            }
            if (text.isEmpty()) Spacer(Modifier.height(48.dp))
            else Text(
                text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
            )
        }
        // One call site, so going from local to feed loading never restarts the spinner.
        ShowNotesBody.LOADING_LOCAL, ShowNotesBody.LOADING_FEED ->
            NotesLoading(wait = body == ShowNotesBody.LOADING_LOCAL)
        ShowNotesBody.EMPTY -> Text(
            "This episode has no show notes.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

/** [wait]: hold back 120 ms so a fast local WAL read never flashes. The height is reserved either way. */
@Composable
private fun NotesLoading(wait: Boolean, label: String = "Loading show notes…") {
    var elapsed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(120); elapsed = true }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!wait || elapsed) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private class PlayRef { var current = false; var playing = false }

private fun buildNotes(
    html: String, summary: String, links: TextLinkStyles, stamps: TextLinkStyles, onStamp: (Long) -> Unit,
): AnnotatedString {
    val notes = renderNotes(html, links)
    val base = if (notes.isNotEmpty()) notes else renderNotes(summary, links)
    if (base.isEmpty()) return base
    val ts = Fmt.timestamps(base.text).filter { t -> base.getLinkAnnotations(t.start, t.end).isEmpty() }
    if (ts.isEmpty()) return base
    return buildAnnotatedString {
        append(base)
        for (t in ts) addLink(LinkAnnotation.Clickable("t${t.ms}", stamps) { onStamp(t.ms) }, t.start, t.end)
    }
}

/** HTML or plain text, with bare web addresses linked in both. */
private fun renderNotes(raw: String, links: TextLinkStyles): AnnotatedString {
    if (raw.isBlank()) return AnnotatedString("")
    val text = if (Fmt.hasMarkup(raw)) tidy(AnnotatedString.fromHtml(Fmt.notesHtml(raw), links)) else AnnotatedString(raw.trim())
    val bare = Fmt.links(text.text).filter { text.getLinkAnnotations(it.start, it.end).isEmpty() }
    if (bare.isEmpty()) return text
    return buildAnnotatedString {
        append(text)
        for (l in bare) addLink(LinkAnnotation.Url(l.url, links), l.start, l.end)
    }
}

/** Drops image placeholders, collapses blank-line runs and trims, keeping every link and style. */
private fun tidy(s: AnnotatedString): AnnotatedString {
    val keep = Fmt.tidyRanges(s.text)
    if (keep.size == 1 && keep[0].first == 0 && keep[0].last == s.length - 1) return s
    return buildAnnotatedString { for (r in keep) append(s.subSequence(r.first, r.last + 1)) }
}
