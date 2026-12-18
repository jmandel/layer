package dev.mandel.layer.pods.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.mandel.layer.pods.model.Chapter
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.PlaybackStateUi

/**
 * Programme-time position, advancing every frame between the controller's
 * updates (so the hairline and scrubber glide instead of ticking).
 */
@Composable
fun rememberLivePosition(p: PlaybackStateUi): State<Long> = produceState(p.positionMs, p.positionMs, p.isPlaying, p.speed, p.episode?.id) {
    val base = p.positionMs
    val t0 = System.currentTimeMillis()
    value = base
    if (!p.isPlaying || p.isBuffering) return@produceState
    while (true) withFrameMillis {
        val v = base + ((System.currentTimeMillis() - t0) * p.speed).toLong()
        value = if (p.durationMs > 0) v.coerceAtMost(p.durationMs) else v
    }
}

private fun PlaybackStateUi.duration(): Long = if (durationMs > 0) durationMs else episode?.effectiveDurationMs ?: 0L

/** 64 dp, the same geometry as a row, with a 2 dp progress hairline on top. Tap opens the player. */
@Composable
fun MiniPlayer(a: Actions, p: PlaybackStateUi) {
    val ep = p.episode ?: return
    val pos by rememberLivePosition(p)
    val dur = p.duration()
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 2.dp) {
        Column(Modifier.navigationBarsPadding()) {
            Hairline(true, if (dur > 0) pos.toFloat() / dur else 0f, track = MaterialTheme.colorScheme.surfaceContainerHighest)
            Row(
                Modifier.fillMaxWidth().height(64.dp).clickable(onClickLabel = "Open player") { a.vm.overlay = Overlay.Player }
                    .padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Artwork(ep.imageUrl, p.feed?.title ?: ep.showTitle, Modifier.fillMaxHeight().aspectRatio(1f), fallbackUrl = p.feed?.imageUrl)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(ep.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val sub = when {
                        p.isBuffering -> "Loading…"
                        p.canUndoAdSkip -> "Ad skipped"
                        dur > 0 -> listOf(p.feed?.title ?: ep.showTitle, Fmt.words(dur - pos) + " left").filter { it.isNotBlank() }.joinToString(" · ")
                        else -> p.feed?.title ?: ep.showTitle
                    }
                    Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                PlayPauseButton(a, p, Modifier.size(48.dp))
                IconButton(onClick = { a.tick(); a.c.skipForward() }) { Icon(Icons.Filled.Forward30, "Forward 30 seconds") }
            }
        }
    }
}

@Composable
private fun PlayPauseButton(a: Actions, p: PlaybackStateUi, modifier: Modifier) {
    IconButton(onClick = { a.tick(); a.c.togglePlayPause() }, modifier = modifier) {
        if (p.isBuffering) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        else Icon(if (p.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (p.isPlaying) "Pause" else "Play", Modifier.size(30.dp))
    }
}

/** Full player: art, programme-time scrubber, transport, speed/sleep/chapters, then Up Next. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerSheet(a: Actions) {
    val p by a.c.playbackState.collectAsState()
    val queue by a.c.queue.collectAsState()
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val ep = p.episode
    LaunchedEffect(ep == null) { if (ep == null) a.dismiss() }
    if (ep == null) return
    var chaptersOpen by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    ModalBottomSheet(onDismissRequest = { a.dismiss() }, sheetState = sheet, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        LazyColumn(state = listState, modifier = Modifier.fillMaxWidth()) {
            item(key = "art") {
                Box(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 16.dp), contentAlignment = Alignment.Center) {
                    Artwork(
                        ep.imageUrl, p.feed?.title ?: ep.showTitle, Modifier.fillMaxWidth(0.66f).aspectRatio(1f), RoundedCornerShape(10),
                        fallbackUrl = p.feed?.imageUrl, size = dev.mandel.layer.pods.art.ArtworkCache.LARGE,
                    )
                }
            }
            item(key = "titles") {
                Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(ep.title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        p.feed?.title ?: ep.showTitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable(onClickLabel = "Open show") { a.dismiss(); a.openShow(ep.feedId) }.padding(4.dp),
                    )
                }
            }
            item(key = "scrub") { Scrubber(a, p) }
            item(key = "transport") { Transport(a, p) }
            item(key = "chips") { Chips(a, p, chaptersOpen) { chaptersOpen = !chaptersOpen } }
            if (chaptersOpen && p.chapters.isNotEmpty()) {
                item(key = "chapters") { Chapters(a, p) }
            }
            item(key = "upnext") {
                HorizontalDivider(Modifier.padding(top = 12.dp))
                Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Up next", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    if (queue.isNotEmpty()) TextButton(onClick = {
                        val saved = queue.map { it.feedId to it.id }
                        a.c.clearQueue()
                        a.snack("Cleared Up Next", "Undo") { a.c.addToQueue(saved) }
                    }) { Text("Clear") }
                }
            }
            if (queue.isEmpty()) item(key = "qempty") {
                Text(
                    "Long-press any episode → Add to Up Next.", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                )
            }
            queueItems(a, queue, listState)
            item(key = "end") { Spacer(Modifier.navigationBarsPadding().height(16.dp)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Scrubber(a: Actions, p: PlaybackStateUi) {
    val live by rememberLivePosition(p)
    val dur = p.duration()
    var dragging by remember { mutableStateOf<Float?>(null) }
    val pos = dragging?.toLong() ?: live
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        currentChapter(p.chapters, pos)?.let {
            Text(
                it.title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp), textAlign = TextAlign.Center,
            )
        }
        Slider(
            value = pos.toFloat().coerceIn(0f, dur.toFloat().coerceAtLeast(1f)),
            onValueChange = { dragging = it },
            onValueChangeFinished = { dragging?.let { a.c.seekTo(it.toLong()) }; dragging = null },
            valueRange = 0f..dur.toFloat().coerceAtLeast(1f),
            enabled = dur > 0,
            modifier = Modifier.semantics { contentDescription = "Position ${Fmt.clock(pos)} of ${Fmt.clock(dur)}" },
            colors = SliderDefaults.colors(inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest),
        )
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(Fmt.clock(pos), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                Fmt.adSummary(p.adCutCount, p.adCutTotalMs), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.tertiary, modifier = Modifier.weight(1f), textAlign = TextAlign.Center, maxLines = 1,
            )
            Text(if (dur > 0) "-" + Fmt.clock(dur - pos) else "", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (p.canUndoAdSkip) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                AssistChip(
                    onClick = { a.tick(); a.c.undoLastAdSkip() },
                    // The engine's label names its detector ("reservoir-free runs"); people just need to know an ad went by.
                    label = { Text("Ad skipped · Undo") },
                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.Undo, null, Modifier.size(18.dp)) },
                )
            }
        }
    }
}

private fun currentChapter(chapters: List<Chapter>, pos: Long): Chapter? =
    chapters.lastOrNull { it.startMs <= pos }

@Composable
private fun Transport(a: Actions, p: PlaybackStateUi) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { a.tick(); a.c.skipBackward() }, modifier = Modifier.size(64.dp)) {
            Icon(Icons.Filled.Replay10, "Back 10 seconds", Modifier.size(36.dp))
        }
        FilledIconButton(onClick = { a.tick(); a.c.togglePlayPause() }, modifier = Modifier.size(80.dp)) {
            if (p.isBuffering) CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp, color = MaterialTheme.colorScheme.onPrimary)
            else Icon(if (p.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (p.isPlaying) "Pause" else "Play", Modifier.size(44.dp))
        }
        IconButton(onClick = { a.tick(); a.c.skipForward() }, modifier = Modifier.size(64.dp)) {
            Icon(Icons.Filled.Forward30, "Forward 30 seconds", Modifier.size(36.dp))
        }
    }
}

private val SPEEDS = listOf(0.8f, 1.0f, 1.1f, 1.2f, 1.3f, 1.5f, 1.75f, 2.0f)
private val SLEEPS = listOf(15, 30, 45, 60, 90)

@Composable
private fun Chips(a: Actions, p: PlaybackStateUi, chaptersOpen: Boolean, onChapters: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
        Box {
            var open by remember { mutableStateOf(false) }
            AssistChip(onClick = { open = true }, label = { Text(Fmt.speed(p.speed)) }, leadingIcon = { Icon(Icons.Filled.Speed, null, Modifier.size(18.dp)) })
            DropdownMenu(open, { open = false }) {
                for (s in SPEEDS) DropdownMenuItem(
                    text = { Text(Fmt.speed(s), fontWeight = if (s == p.speed) FontWeight.SemiBold else FontWeight.Normal) },
                    onClick = { open = false; a.c.setPlaybackSpeed(s) },
                )
            }
        }
        Box {
            var open by remember { mutableStateOf(false) }
            val label = when {
                p.sleepAtEndOfEpisode -> "End of episode"
                p.sleepTimerRemainingMs != null -> Fmt.clock(p.sleepTimerRemainingMs)
                else -> "Sleep"
            }
            AssistChip(onClick = { open = true }, label = { Text(label) }, leadingIcon = { Icon(Icons.Filled.Bedtime, null, Modifier.size(18.dp)) })
            DropdownMenu(open, { open = false }) {
                for (m in SLEEPS) DropdownMenuItem(text = { Text("$m min") }, onClick = { open = false; a.c.setSleepTimer(m) })
                DropdownMenuItem(text = { Text("End of episode") }, onClick = { open = false; a.c.setSleepTimer(-1) })
                if (p.sleepTimerRemainingMs != null || p.sleepAtEndOfEpisode) DropdownMenuItem(text = { Text("Off") }, onClick = { open = false; a.c.setSleepTimer(null) })
            }
        }
        if (p.chapters.isNotEmpty()) AssistChip(
            onClick = onChapters,
            label = { Text(if (chaptersOpen) "Hide chapters" else "${p.chapters.size} chapters") },
            leadingIcon = { Icon(Icons.AutoMirrored.Filled.QueueMusic, null, Modifier.size(18.dp)) },
        )
    }
}

@Composable
private fun Chapters(a: Actions, p: PlaybackStateUi) {
    val live by rememberLivePosition(p)
    val cur = currentChapter(p.chapters, live)
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        for (ch in p.chapters) {
            val here = ch == cur
            Row(
                Modifier.fillMaxWidth()
                    .background(if (here) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                    .clickable { a.tick(); a.c.seekTo(ch.startMs) }
                    .padding(horizontal = 24.dp, vertical = 10.dp),
            ) {
                Text(ch.title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    fontWeight = if (here) FontWeight.SemiBold else FontWeight.Normal)
                Text(Fmt.clock(ch.startMs), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/**
 * Up Next with drag-to-reorder by the handle. The list reorders locally while
 * dragging and commits one move to the controller on release.
 */
private fun androidx.compose.foundation.lazy.LazyListScope.queueItems(a: Actions, queue: List<Episode>, listState: LazyListState) {
    item(key = "queue") { QueueList(a, queue, listState) }
}

@Composable
private fun QueueList(a: Actions, queue: List<Episode>, listState: LazyListState) {
    // Inside the sheet's LazyColumn the queue is short (tens, not thousands): a plain Column keeps drag math simple.
    val items = remember(queue) { queue.toMutableStateList() }
    var dragKey by remember { mutableStateOf<String?>(null) }
    var dragFrom by remember { mutableStateOf(-1) }
    var offset by remember { mutableFloatStateOf(0f) }
    val heights = remember { HashMap<String, Int>() }
    Column(Modifier.fillMaxWidth()) {
        for (ep in items) key(ep.mediaId) {
            // key(): the row's composition (and its drag gesture) moves with the item when the list reorders.
            val key = ep.mediaId
            val dragging = key == dragKey
            Box(
                Modifier
                    .zIndex(if (dragging) 1f else 0f)
                    .graphicsLayer { translationY = if (dragging) offset else 0f }
                    .then(if (dragging) Modifier.shadow(6.dp) else Modifier)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .onSizeChanged { heights[key] = it.height },
            ) {
                TwoLineRow(
                    title = ep.title,
                    subtitle = listOf(ep.showTitle, if (ep.isInProgress) Fmt.left(ep) else Fmt.words(ep.effectiveDurationMs)).filter { it.isNotBlank() }.joinToString(" · "),
                    onClick = { a.play(ep) }, onLongClick = { a.episodeSheet(ep, fromShow = false) },
                    leading = { m -> Artwork(ep.imageUrl, ep.showTitle, m) },
                ) {
                    IconButton(onClick = { a.c.removeFromQueue(ep.feedId, ep.id) }) { Icon(Icons.Filled.Close, "Remove from Up Next", Modifier.size(20.dp)) }
                    Icon(
                        Icons.Filled.DragHandle, "Drag to reorder",
                        Modifier.size(40.dp).padding(8.dp).pointerInput(key, queue) {
                            detectDragGestures(
                                onDragStart = { dragKey = key; dragFrom = items.indexOfFirst { it.mediaId == key }; offset = 0f; a.tick() },
                                onDragEnd = {
                                    val to = items.indexOfFirst { it.mediaId == key }
                                    if (dragFrom >= 0 && to >= 0 && to != dragFrom) a.c.moveQueueItem(dragFrom, to)
                                    dragKey = null; offset = 0f
                                },
                                onDragCancel = { dragKey = null; offset = 0f; items.clear(); items.addAll(queue) },
                            ) { change, amount ->
                                change.consume()
                                offset += amount.y
                                val idx = items.indexOfFirst { it.mediaId == key }
                                val h = heights[key] ?: return@detectDragGestures
                                if (offset > h / 2f && idx < items.lastIndex) {
                                    val next = heights[items[idx + 1].mediaId] ?: h
                                    items.add(idx + 1, items.removeAt(idx)); offset -= next
                                } else if (offset < -h / 2f && idx > 0) {
                                    val prev = heights[items[idx - 1].mediaId] ?: h
                                    items.add(idx - 1, items.removeAt(idx)); offset += prev
                                }
                            }
                        },
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
