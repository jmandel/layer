package dev.mandel.layer.pods.ui

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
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
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mandel.layer.pods.model.Chapter
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.PlaybackStateUi
import dev.mandel.layer.pods.model.SleepTimerKeypad
import dev.mandel.layer.pods.model.SleepTimerPresets
import kotlinx.coroutines.delay
import kotlin.math.abs

private class LivePosRef { var lastMs: Long = 0L }

/**
 * Programme-time position, advancing every frame on a monotonic clock between
 * controller updates without 500 ms backward micro-jumps (P3).
 */
@Composable
fun rememberLivePosition(p: PlaybackStateUi): State<Long> {
    val ref = remember(p.episode?.mediaId) { LivePosRef().also { it.lastMs = p.positionMs } }
    return produceState(p.positionMs, p.positionMs, p.isPlaying, p.isBuffering, p.speed, p.episode?.mediaId) {
        val reported = p.positionMs
        // Ignore small (<550 ms) poll jitter behind our extrapolated position while playing; honor real seeks immediately.
        val base = if (p.isPlaying && !p.isBuffering && reported < ref.lastMs && ref.lastMs - reported < 550L) {
            ref.lastMs
        } else {
            reported
        }
        val t0 = SystemClock.elapsedRealtime()
        ref.lastMs = base
        value = base
        if (!p.isPlaying || p.isBuffering) return@produceState
        while (true) withFrameMillis {
            val v = base + ((SystemClock.elapsedRealtime() - t0) * p.speed).toLong()
            val clamped = if (p.durationMs > 0) v.coerceAtMost(p.durationMs) else v
            ref.lastMs = clamped
            value = clamped
        }
    }
}

private fun PlaybackStateUi.duration(): Long = if (durationMs > 0) durationMs else episode?.effectiveDurationMs ?: 0L

/**
 * The one persistent bottom bar. Left-thumb first: the 52 dp ⏸/▶ sits at the
 * far left (a ring spins round it while a play is connecting, probing for ads
 * or buffering), then art + title + live status (tap opens the full player),
 * then −10 / +30 on the right — or a dismiss ✕ when paused/ended (P9).
 */
@Composable
fun MiniPlayer(a: Actions, p: PlaybackStateUi) {
    val ep = p.episode ?: return
    // The live position is read only where it's drawn (hairline) or when the words change
    // (a minute), so the bar doesn't recompose every frame while playing.
    val pos = rememberLivePosition(p)
    val dur = p.duration()
    val loading = Fmt.loading(p)
    val canDismiss = !p.isPlaying && !p.isLoading && !p.isBuffering
    val subtitle by remember(p, pos) { derivedStateOf { Fmt.miniSubtitle(p, pos.value, dur) } }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 2.dp) {
        Column(Modifier.navigationBarsPadding()) {
            if (loading) Hairline(true, null, track = MaterialTheme.colorScheme.surfaceContainerHighest)
            else ProgressHairline(pos, dur)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val wide = maxWidth >= 500.dp
                Row(
                    Modifier.fillMaxWidth().height(64.dp).padding(start = 6.dp, end = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PlayPauseButton(a, p)
                    Row(
                        Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(12.dp))
                            .clickable(onClickLabel = "Open player") { a.vm.overlay = Overlay.Player }
                            .padding(horizontal = 6.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Artwork(ep.imageUrl, p.feed?.title ?: ep.showTitle, Modifier.fillMaxHeight().aspectRatio(1f), fallbackUrl = p.feed?.imageUrl)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(ep.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                subtitle, style = MaterialTheme.typography.bodyMedium,
                                color = if (loading) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    }
                    if (!canDismiss || wide) {
                        IconButton(onClick = { a.tick(); a.c.skipBackward() }) { Icon(Icons.Filled.Replay10, "Back 10 seconds") }
                    }
                    if (!canDismiss || wide || !ep.played) {
                        IconButton(onClick = { a.tick(); a.c.skipForward() }) { Icon(Icons.Filled.Forward30, "Forward 30 seconds") }
                    }
                    if (canDismiss) {
                        IconButton(onClick = { a.tick(); a.c.dismissMiniPlayer() }) { Icon(Icons.Filled.Close, "Dismiss player") }
                    }
                }
            }
        }
    }
}

/** 2 dp progress over the bar; position is read in the draw phase only. */
@Composable
private fun ProgressHairline(pos: State<Long>, dur: Long) {
    val fill = MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    Canvas(Modifier.fillMaxWidth().height(2.dp)) {
        drawRect(track)
        if (dur > 0) drawRect(fill, size = Size(size.width * (pos.value.toFloat() / dur).coerceIn(0f, 1f), size.height))
    }
}

/**
 * ⏸/▶ as a filled 44 dp disc in a 52 dp target. The glyph is what a tap does *now*:
 * it shows ⏸ the moment Play is tapped (so Pause works mid-connect) and ▶ the moment Pause is.
 * Loading progress is owned exclusively by the bar's single 2 dp hairline + status text.
 */
@Composable
private fun PlayPauseButton(a: Actions, p: PlaybackStateUi) {
    val playing = p.isPlaying || p.isLoading
    Box(Modifier.size(52.dp), contentAlignment = Alignment.Center) {
        FilledIconButton(onClick = { a.togglePlayPause() }, modifier = Modifier.size(44.dp)) {
            Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (playing) "Pause" else "Play", Modifier.size(28.dp))
        }
    }
}

/**
 * Full player: art, titles (the episode title opens its page: notes and
 * chapters), live status while loading, programme-time scrubber, transport,
 * speed/sleep/chapters. Nothing plays after this episode ends.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerSheet(a: Actions) {
    val p by a.c.playbackState.collectAsState()
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val ep = p.episode
    LaunchedEffect(ep == null) { if (ep == null) a.dismiss() }
    if (ep == null) return
    var chaptersOpen by remember { mutableStateOf(false) }
    var sleepSheetOpen by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val loading = Fmt.loading(p)

    ModalBottomSheet(onDismissRequest = { a.dismiss() }, sheetState = sheet, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth()) {
            // Single consistent playback loading indicator inside the full player (mirrors MiniPlayer).
            Hairline(active = loading, fraction = null)
            // M8: Two-pane layout on unfolded Fold / landscape so transport controls are never pushed off-screen.
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val twoPane = Fmt.playerTwoPane(maxWidth.value, maxHeight.value)
                val artSize = Fmt.playerArtSizeDp(maxWidth.value, maxHeight.value, twoPane).dp
                if (twoPane) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.weight(0.42f).navigationBarsPadding().padding(end = 12.dp, top = 8.dp, bottom = 16.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Artwork(
                                ep.imageUrl, p.feed?.title ?: ep.showTitle, Modifier.size(artSize), RoundedCornerShape(10),
                                fallbackUrl = p.feed?.imageUrl, size = dev.mandel.layer.pods.art.ArtworkCache.LARGE,
                            )
                        }
                        LazyColumn(state = listState, modifier = Modifier.weight(0.58f)) {
                            item(key = "titles") { PlayerTitles(a, p, ep) }
                            item(key = "scrub") { Scrubber(a, p) }
                            item(key = "transport") { Transport(a, p) }
                            item(key = "chips") {
                                Chips(
                                    a = a,
                                    p = p,
                                    chaptersOpen = chaptersOpen,
                                    onChapters = { chaptersOpen = !chaptersOpen },
                                    onOpenSleep = { sleepSheetOpen = true },
                                )
                            }
                            if (chaptersOpen && p.chapters.isNotEmpty()) {
                                item(key = "chapters") { Chapters(a, p) }
                            }
                            item(key = "end") { Spacer(Modifier.navigationBarsPadding().height(16.dp)) }
                        }
                    }
                } else {
                    LazyColumn(state = listState, modifier = Modifier.fillMaxWidth()) {
                        item(key = "art") {
                            Box(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 12.dp), contentAlignment = Alignment.Center) {
                                Artwork(
                                    ep.imageUrl, p.feed?.title ?: ep.showTitle, Modifier.size(artSize), RoundedCornerShape(10),
                                    fallbackUrl = p.feed?.imageUrl, size = dev.mandel.layer.pods.art.ArtworkCache.LARGE,
                                )
                            }
                        }
                        item(key = "titles") { PlayerTitles(a, p, ep) }
                        item(key = "scrub") { Scrubber(a, p) }
                        item(key = "transport") { Transport(a, p) }
                        item(key = "chips") {
                            Chips(
                                a = a,
                                p = p,
                                chaptersOpen = chaptersOpen,
                                onChapters = { chaptersOpen = !chaptersOpen },
                                onOpenSleep = { sleepSheetOpen = true },
                            )
                        }
                        if (chaptersOpen && p.chapters.isNotEmpty()) {
                            item(key = "chapters") { Chapters(a, p) }
                        }
                        item(key = "end") { Spacer(Modifier.navigationBarsPadding().height(16.dp)) }
                    }
                }
            }
        }
    }

    if (sleepSheetOpen) {
        SleepTimerSheet(a = a, p = p, onDismiss = { sleepSheetOpen = false })
    }
}

@Composable
private fun PlayerTitles(a: Actions, p: PlaybackStateUi, ep: Episode) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            ep.title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClickLabel = "Open episode") { a.openEpisode(ep) }.padding(4.dp),
        )
        Text(
            p.feed?.title ?: ep.showTitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClickLabel = "Open show") { a.dismiss(); a.openShow(ep.feedId) }.padding(4.dp),
        )
        val status = if (Fmt.loading(p)) Fmt.miniSubtitle(p, 0L, 0L) else ""
        Text(
            status, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, maxLines = 1,
            modifier = Modifier.height(20.dp).semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Scrubber(a: Actions, p: PlaybackStateUi) {
    val live by rememberLivePosition(p)
    val dur = p.duration()
    var dragging by remember(p.episode?.mediaId) { mutableStateOf<Float?>(null) }
    // Hold released thumb position until ExoPlayer reports the seek target so the scrubber never snaps back for 1 frame (P4).
    var pendingSeek by remember(p.episode?.mediaId) { mutableStateOf<Long?>(null) }
    LaunchedEffect(pendingSeek, p.positionMs) {
        val target = pendingSeek ?: return@LaunchedEffect
        if (abs(p.positionMs - target) <= 1_500L) {
            pendingSeek = null
        } else {
            delay(1_500L)
            pendingSeek = null
        }
    }
    val pos = dragging?.toLong() ?: pendingSeek ?: live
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
            onValueChangeFinished = {
                val target = dragging?.toLong()
                if (target != null) {
                    pendingSeek = target
                    a.c.seekTo(target)
                }
                dragging = null
            },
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
        val playing = p.isPlaying || p.isLoading
        Box(Modifier.size(92.dp), contentAlignment = Alignment.Center) {
            FilledIconButton(onClick = { a.togglePlayPause() }, modifier = Modifier.size(80.dp)) {
                Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (playing) "Pause" else "Play", Modifier.size(44.dp))
            }
        }
        IconButton(onClick = { a.tick(); a.c.skipForward() }, modifier = Modifier.size(64.dp)) {
            Icon(Icons.Filled.Forward30, "Forward 30 seconds", Modifier.size(36.dp))
        }
    }
}

private val SPEEDS = listOf(0.8f, 1.0f, 1.1f, 1.2f, 1.3f, 1.5f, 1.75f, 2.0f)

@Composable
private fun Chips(
    a: Actions,
    p: PlaybackStateUi,
    chaptersOpen: Boolean,
    onChapters: () -> Unit,
    onOpenSleep: () -> Unit,
) {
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
        val sleepLabel = when {
            p.sleepAtEndOfEpisode -> "End of episode"
            p.sleepTimerRemainingMs != null -> Fmt.clock(p.sleepTimerRemainingMs)
            else -> "Sleep"
        }
        AssistChip(
            onClick = { a.tick(); onOpenSleep() },
            label = { Text(sleepLabel) },
            leadingIcon = { Icon(Icons.Filled.Bedtime, null, Modifier.size(18.dp)) },
        )
        if (p.chapters.isNotEmpty()) AssistChip(
            onClick = onChapters,
            label = { Text(if (chaptersOpen) "Hide chapters" else "${p.chapters.size} chapters") },
            leadingIcon = { Icon(Icons.AutoMirrored.Filled.QueueMusic, null, Modifier.size(18.dp)) },
        )
    }
}

/**
 * Sleep timer picker: remembered duration chips (with `×` / long-press removal for custom presets),
 * "End of episode", "Off" when active, and a compact built-in 4×3 numeric keypad (zero system IME!).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
private fun SleepTimerSheet(a: Actions, p: PlaybackStateUi, onDismiss: () -> Unit) {
    val presets by a.c.sleepTimerPresets.collectAsState()
    var digits by remember { mutableStateOf("") }
    val parsed = SleepTimerKeypad.parseMinutes(digits)
    val active = p.sleepTimerRemainingMs != null || p.sleepAtEndOfEpisode
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Sleep timer", style = MaterialTheme.typography.titleLarge)
                    if (active) {
                        val activeText = if (p.sleepAtEndOfEpisode) {
                            "Stops at end of episode"
                        } else {
                            "${Fmt.clock(p.sleepTimerRemainingMs ?: 0L)} remaining"
                        }
                        Text(activeText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
                if (active) {
                    TextButton(onClick = { a.tick(); a.c.setSleepTimer(null); onDismiss() }) {
                        Text("Off")
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // Remembered preset chips + End of episode
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (m in presets) {
                    val isCustom = SleepTimerPresets.isCustomPreset(m)
                    SleepPresetChip(
                        label = "${m}m",
                        removable = isCustom,
                        onClick = { a.tick(); a.c.setSleepTimer(m); onDismiss() },
                        onRemove = { a.tick(); a.c.removeSleepTimerPreset(m) },
                    )
                }
                SleepPresetChip(
                    label = "End of episode",
                    removable = false,
                    onClick = { a.tick(); a.c.setSleepTimer(-1); onDismiss() },
                    onRemove = {},
                )
            }

            Spacer(Modifier.height(16.dp))

            // Live centered readout for custom duration
            Text(
                text = SleepTimerKeypad.readout(digits),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = if (parsed != null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            )

            Spacer(Modifier.height(10.dp))

            // Compact 4x3 on-screen numeric keypad (1..9 / ⌫ 0 ✓) — NO system IME pop-up!
            Column(
                modifier = Modifier.widthIn(max = 320.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val rows = listOf(
                    listOf('1', '2', '3'),
                    listOf('4', '5', '6'),
                    listOf('7', '8', '9'),
                )
                for (row in rows) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (d in row) {
                            KeypadKey(
                                modifier = Modifier.weight(1f),
                                label = d.toString(),
                                onClick = { a.tick(); digits = SleepTimerKeypad.appendDigit(digits, d) },
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    KeypadIconKey(
                        modifier = Modifier.weight(1f),
                        icon = Icons.AutoMirrored.Filled.Backspace,
                        description = "Backspace",
                        enabled = digits.isNotEmpty(),
                        highlighted = false,
                        onClick = { a.tick(); digits = SleepTimerKeypad.backspace(digits) },
                    )
                    KeypadKey(
                        modifier = Modifier.weight(1f),
                        label = "0",
                        onClick = { a.tick(); digits = SleepTimerKeypad.appendDigit(digits, '0') },
                    )
                    KeypadIconKey(
                        modifier = Modifier.weight(1f),
                        icon = Icons.Filled.Check,
                        description = "Start sleep timer",
                        enabled = parsed != null,
                        highlighted = true,
                        onClick = {
                            val m = parsed ?: return@KeypadIconKey
                            a.tick()
                            a.c.setCustomSleepTimer(m)
                            onDismiss()
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SleepPresetChip(
    label: String,
    removable: Boolean,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(16.dp))
            .combinedClickable(
                role = Role.Button,
                onClickLabel = "Set sleep timer to $label",
                onClick = onClick,
                onLongClick = if (removable) onRemove else null,
                onLongClickLabel = if (removable) "Remove $label preset" else null,
            ),
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = if (removable) 6.dp else 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 1,
            )
            if (removable) {
                Spacer(Modifier.width(4.dp))
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(role = Role.Button, onClickLabel = "Remove $label") { onRemove() }
                        .semantics { contentDescription = "Remove $label preset" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
        }
    }
}

@Composable
private fun KeypadKey(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier
            .heightIn(min = 54.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun KeypadIconKey(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    enabled: Boolean,
    highlighted: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = when {
        highlighted && enabled -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val fg = when {
        highlighted && enabled -> MaterialTheme.colorScheme.onPrimary
        else -> MaterialTheme.colorScheme.onSurface
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = bg,
        modifier = modifier
            .heightIn(min = 54.dp)
            .alpha(if (enabled) 1f else 0.42f)
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = description, onClick = onClick)
            .semantics { contentDescription = description },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(24.dp))
        }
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
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .background(if (here) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                    .clickable { a.tick(); a.c.seekTo(ch.startMs) }
                    .padding(horizontal = 24.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(ch.title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    fontWeight = if (here) FontWeight.SemiBold else FontWeight.Normal)
                Text(Fmt.clock(ch.startMs), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
