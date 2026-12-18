package dev.mandel.layer.pods.ui

import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Forward30
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.automirrored.rounded.Undo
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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

/** Width of [DeckTransport]: 48 dp, play 56 dp, 48 dp, and two 4 dp gaps. */
private val TransportWidth = 160.dp

/**
 * The persistent player deck, docked under every screen. Play sits dead centre
 * (the two flanks have equal weight, whatever is in them), so either thumb
 * reaches it and it never moves.
 *
 * Folded (<600 dp), two 48 dp rows: what's playing (tap opens the full
 * player), then speed · −10 ⏯ +30 · sleep. Open or landscape: one 68 dp row,
 * info left, transport centre, controls right.
 *
 * The flanks change with the moment: speed becomes Undo for the ~15 s after an
 * ad skip, and folded, sleep gives way to dismiss once paused with no timer
 * running (there's nothing left to put to sleep). Playback loading is the top
 * hairline plus the status line, and nothing else. The dock in Root.kt owns
 * the navigation bar inset.
 */
@Composable
fun MiniPlayer(a: Actions, p: PlaybackStateUi) {
    val ep = p.episode ?: return
    // The live position is read only where it's drawn (hairline), or derived into words that change
    // once a minute or once a chapter, so the deck never recomposes per frame.
    val pos = rememberLivePosition(p)
    val dur = p.duration()
    val chapters = p.chapters
    val chapter by remember(pos, chapters) { derivedStateOf { Fmt.chapterTitleAt(chapters, pos.value) } }
    val second = remember(pos) { derivedStateOf { pos.value / 1000L } }
    val remaining by remember(second, dur) { derivedStateOf { Fmt.deckRemaining(second.value * 1000L, dur) } }
    val loading = Fmt.loading(p)
    // ⏸ the moment Play is tapped (so Pause works mid-connect), ▶ the moment Pause is.
    val playing = p.isPlaying || p.isLoading
    val canDismiss = !p.isPlaying && !p.isLoading && !p.isBuffering
    val undo = p.recentAdSkipActive
    val sleeping = p.sleepTimerRemainingMs != null
    val sleepLeft = Fmt.sleepCountdown(p.sleepTimerRemainingMs)
    val subtitle = Fmt.deckSubtitle(p, chapter)
    val show = p.feed?.title ?: ep.showTitle
    val fontScale = LocalDensity.current.fontScale

    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val width = maxWidth
            if (width >= 600.dp) {
                Row(Modifier.fillMaxWidth().height(68.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    DeckInfo(
                        a, ep, show, p.feed?.imageUrl, subtitle, remaining, loading, art = 44.dp,
                        modifier = Modifier.weight(1f).fillMaxHeight().padding(vertical = 4.dp).clip(RoundedCornerShape(16.dp)),
                    )
                    DeckTransport(a, playing)
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                        SpeedOrUndo(a, p.speed, undo, "Undo skip")
                        SleepButton(a, sleepLeft, stacked = false)
                        if (canDismiss) DismissButton(a)
                    }
                }
            } else {
                // What one flank has to itself; larger text needs more of it.
                val flank = (width - 8.dp - TransportWidth) / 2
                val undoLabel = if (flank >= 108.dp * fontScale) "Undo skip" else "Undo"
                val showSleep = !canDismiss || sleeping
                Column(Modifier.fillMaxWidth()) {
                    DeckInfo(
                        a, ep, show, p.feed?.imageUrl, subtitle, remaining, loading, art = 40.dp,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    )
                    Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { SpeedOrUndo(a, p.speed, undo, undoLabel) }
                        DeckTransport(a, playing)
                        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                            if (showSleep) SleepButton(a, sleepLeft, stacked = canDismiss && flank < 124.dp * fontScale)
                            if (canDismiss) DismissButton(a)
                        }
                    }
                }
            }
            // Over the top edge rather than above it: the deck is 96 dp with both rows full 48 dp targets.
            if (loading) Hairline(true, null, track = MaterialTheme.colorScheme.surfaceContainerHighest)
            else ProgressHairline(pos, dur)
        }
    }
}

/** What's playing: art, title, one live line, time left. The whole area opens the full player. */
@Composable
private fun DeckInfo(
    a: Actions, ep: Episode, show: String, showArt: String?, subtitle: String, remaining: String, loading: Boolean,
    art: Dp, modifier: Modifier,
) = Row(
    modifier.clickable(role = Role.Button, onClickLabel = "Open player") { a.vm.overlay = Overlay.Player }
        .padding(horizontal = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Artwork(ep.imageUrl, show, Modifier.size(art), fallbackUrl = showArt)
    Spacer(Modifier.width(10.dp))
    Column(Modifier.weight(1f)) {
        Text(ep.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            subtitle, style = MaterialTheme.typography.bodySmall,
            color = if (loading) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    if (remaining.isNotEmpty() && !loading) {
        Spacer(Modifier.width(12.dp))
        Text(
            remaining, style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
        )
    }
}

/** −10, ⏯, +30: fixed width, so it stays centred between the flanks. */
@Composable
private fun DeckTransport(a: Actions, playing: Boolean) = Row(
    Modifier.width(TransportWidth), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically,
) {
    IconButton(onClick = { a.tick(); a.c.skipBackward(10_000L) }, modifier = Modifier.size(48.dp)) {
        Icon(Icons.Rounded.Replay10, "Back 10 seconds", Modifier.size(28.dp))
    }
    PlayPauseButton(a, playing)
    IconButton(onClick = { a.tick(); a.c.skipForward(30_000L) }, modifier = Modifier.size(48.dp)) {
        Icon(Icons.Rounded.Forward30, "Forward 30 seconds", Modifier.size(28.dp))
    }
}

/** The speed pill, which turns into Undo while an automatic ad skip can still be taken back. */
@Composable
private fun SpeedOrUndo(a: Actions, speed: Float, undo: Boolean, undoLabel: String) {
    var open by remember { mutableStateOf(false) }
    Box(contentAlignment = Alignment.Center) {
        AnimatedContent(
            targetState = undo,
            transitionSpec = {
                (fadeIn(tween(160)) + scaleIn(tween(160), initialScale = 0.92f)) togetherWith fadeOut(tween(90)) using SizeTransform(clip = false)
            },
            contentAlignment = Alignment.Center,
            label = "speed or undo",
        ) { canUndo ->
            if (canUndo) DeckPill(
                undoLabel, "Undo ad skip", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer,
                icon = Icons.AutoMirrored.Rounded.Undo,
            ) { a.tick(); a.c.undoLastAdSkip() }
            else DeckPill(
                Fmt.speed(speed), "Playback speed, ${Fmt.speed(speed)}",
                MaterialTheme.colorScheme.surfaceContainerHighest, MaterialTheme.colorScheme.onSurfaceVariant,
            ) { open = true }
        }
        // Outside the morph, so an ad skip doesn't snatch an open menu away.
        SpeedMenu(a, speed, open) { open = false }
    }
}

/**
 * Sleep timer: a bare moon, or a tonal pill counting down while one runs.
 * [stacked] puts the countdown under the moon in a plain 48 dp square, for a
 * cover-screen flank that also holds dismiss.
 */
@Composable
private fun SleepButton(a: Actions, left: String, stacked: Boolean) {
    val open: () -> Unit = { a.tick(); a.vm.overlay = Overlay.SleepTimer }
    val description = if (left.isEmpty()) "Sleep timer" else "Sleep timer, $left left"
    when {
        left.isEmpty() -> IconButton(onClick = open, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Rounded.Bedtime, description, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        stacked -> Column(
            Modifier.size(48.dp).clip(RoundedCornerShape(16.dp))
                .clickable(role = Role.Button, onClick = open)
                .semantics { contentDescription = description },
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
        ) {
            Icon(Icons.Rounded.Bedtime, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
            Text(
                left, style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.primary, maxLines = 1, softWrap = false,
            )
        }
        else -> DeckPill(
            left, description, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer,
            icon = Icons.Rounded.Bedtime, onClick = open,
        )
    }
}

@Composable
private fun DismissButton(a: Actions) = IconButton(onClick = { a.tick(); a.c.dismissMiniPlayer() }, modifier = Modifier.size(48.dp)) {
    Icon(Icons.Rounded.Close, "Dismiss player", Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** A 32 dp pill inside a 48 dp target. */
@Composable
private fun DeckPill(text: String, description: String, container: Color, content: Color, icon: ImageVector? = null, onClick: () -> Unit) = Box(
    Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).clip(CircleShape)
        .clickable(role = Role.Button, onClick = onClick)
        .semantics { contentDescription = description },
    contentAlignment = Alignment.Center,
) {
    Row(
        Modifier.heightIn(min = 32.dp).clip(CircleShape).background(container).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(16.dp), tint = content)
            Spacer(Modifier.width(4.dp))
        }
        Text(
            text, style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
            color = content, maxLines = 1, softWrap = false,
        )
    }
}

/** 2 dp progress over the deck; position is read in the draw phase only. */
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
 * ⏸/▶ as a filled 56 × 44 dp pill in a 56 × 48 dp target. The glyph is what a tap does *now*.
 * Loading progress is owned exclusively by the deck's single 2 dp hairline + status text.
 */
@Composable
private fun PlayPauseButton(a: Actions, playing: Boolean) {
    // The whole box takes the tap; only the pill inside it ripples.
    val touch = remember { MutableInteractionSource() }
    Box(
        Modifier.size(width = 56.dp, height = 48.dp)
            .clickable(interactionSource = touch, indication = null, role = Role.Button) { a.togglePlayPause() },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(width = 56.dp, height = 44.dp).clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
                .indication(touch, LocalIndication.current),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (playing) "Pause" else "Play",
                Modifier.size(28.dp), tint = MaterialTheme.colorScheme.onPrimary,
            )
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
                    leadingIcon = { Icon(Icons.AutoMirrored.Rounded.Undo, null, Modifier.size(18.dp)) },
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
            Icon(Icons.Rounded.Replay10, "Back 10 seconds", Modifier.size(36.dp))
        }
        val playing = p.isPlaying || p.isLoading
        Box(Modifier.size(92.dp), contentAlignment = Alignment.Center) {
            FilledIconButton(onClick = { a.togglePlayPause() }, modifier = Modifier.size(80.dp)) {
                Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (playing) "Pause" else "Play", Modifier.size(44.dp))
            }
        }
        IconButton(onClick = { a.tick(); a.c.skipForward() }, modifier = Modifier.size(64.dp)) {
            Icon(Icons.Rounded.Forward30, "Forward 30 seconds", Modifier.size(36.dp))
        }
    }
}

private val SPEEDS = listOf(0.8f, 1.0f, 1.1f, 1.2f, 1.3f, 1.5f, 1.75f, 2.0f)

/** The speeds, current one checked; anchored to whatever opened it (the deck's pill or the full player's chip). */
@Composable
private fun SpeedMenu(a: Actions, speed: Float, open: Boolean, onDismiss: () -> Unit) {
    DropdownMenu(expanded = open, onDismissRequest = onDismiss) {
        for (s in SPEEDS) {
            val current = abs(s - speed) < 0.01f
            DropdownMenuItem(
                text = {
                    Text(
                        Fmt.speed(s), style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"),
                        fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    )
                },
                leadingIcon = {
                    if (current) Icon(Icons.Rounded.Check, "Current speed", tint = MaterialTheme.colorScheme.primary)
                    else Spacer(Modifier.size(24.dp))
                },
                onClick = { onDismiss(); a.tick(); a.c.setPlaybackSpeed(s) },
            )
        }
    }
}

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
            AssistChip(onClick = { open = true }, label = { Text(Fmt.speed(p.speed)) }, leadingIcon = { Icon(Icons.Rounded.Speed, null, Modifier.size(18.dp)) })
            SpeedMenu(a, p.speed, open) { open = false }
        }
        val sleepLabel = p.sleepTimerRemainingMs?.let(Fmt::clock) ?: "Sleep"
        AssistChip(
            onClick = { a.tick(); onOpenSleep() },
            label = { Text(sleepLabel) },
            leadingIcon = { Icon(Icons.Rounded.Bedtime, null, Modifier.size(18.dp)) },
        )
        if (p.chapters.isNotEmpty()) AssistChip(
            onClick = onChapters,
            label = { Text(if (chaptersOpen) "Hide chapters" else "${p.chapters.size} chapters") },
            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.QueueMusic, null, Modifier.size(18.dp)) },
        )
    }
}

/** [SleepTimerSheet] opened from the player deck, over any screen; gone if the player is. */
@Composable
internal fun SleepTimerOverlay(a: Actions) {
    val p by a.c.playbackState.collectAsState()
    val ended = p.episode == null
    LaunchedEffect(ended) { if (ended) a.dismiss() }
    if (!ended) SleepTimerSheet(a = a, p = p, onDismiss = { a.dismiss() })
}

/**
 * Sleep timer picker: remembered duration chips (with `×` / long-press removal for custom presets),
 * "Off" when active, and a compact built-in 4×3 numeric keypad (zero system IME!).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun SleepTimerSheet(a: Actions, p: PlaybackStateUi, onDismiss: () -> Unit) {
    val presets by a.c.sleepTimerPresets.collectAsState()
    var digits by remember { mutableStateOf("") }
    val parsed = SleepTimerKeypad.parseMinutes(digits)
    val remainingMs = p.sleepTimerRemainingMs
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
                    if (remainingMs != null) {
                        Text(
                            "${Fmt.clock(remainingMs)} remaining",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                if (remainingMs != null) {
                    TextButton(onClick = { a.tick(); a.c.setSleepTimer(null); onDismiss() }) {
                        Text("Off")
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // Remembered preset chips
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
                        icon = Icons.AutoMirrored.Rounded.Backspace,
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
                        icon = Icons.Rounded.Check,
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
            modifier = Modifier.padding(start = 14.dp, end = if (removable) 0.dp else 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 1,
            )
            if (removable) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(role = Role.Button, onClickLabel = "Remove $label") { onRemove() }
                        .semantics { contentDescription = "Remove $label preset" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Rounded.Close,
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
    icon: ImageVector,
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
                    .background(if (here) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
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
