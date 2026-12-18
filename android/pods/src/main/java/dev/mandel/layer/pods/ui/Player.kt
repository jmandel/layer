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
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.AssistChip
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
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

/** Dock content (player deck, download strip) is centred and caps out on wide tablets/landscape; on folded & unfolded Fold it aligns flush with the 16 dp list rails above. Surfaces and hairlines always run edge to edge. */
internal val DockMaxWidth = 720.dp

/** Where visible content starts and ends in both deck rows: art and speed pill on the left, time left and sleep on the right. */
private val DeckEdge = DeckMetrics.EDGE.dp

/** Every control in the deck's second row is this tall, so all their centres share one line. */
private val ControlsHeight = 56.dp

/** How wide a deck control's touch target is. */
private val DeckTouch = DeckMetrics.TOUCH.dp

private val PlayHeight = 52.dp

/** Text that centres on its glyphs: no font padding, no leftover line height above or below. */
private fun TextStyle.opticallyCentred(): TextStyle = copy(
    platformStyle = PlatformTextStyle(includeFontPadding = false),
    lineHeightStyle = LineHeightStyle(alignment = LineHeightStyle.Alignment.Center, trim = LineHeightStyle.Trim.Both),
)

/**
 * The persistent player deck, docked under every screen (unfolded, under the
 * right half): the same two rows everywhere, sized by [DeckMetrics]. What's
 * playing (tap opens the full player, which has the scrubber),
 * then speed · −10 ⏯ +30 · sleep. Play sits dead centre (the two flanks have
 * equal weight, whatever is in them), so either thumb reaches it and it never
 * moves.
 *
 * 126 dp tall at default text size: 2 hairline + 8 + 52 info + 2 + 56 controls + 6.
 * The 48 dp art and 52 dp play pill sit 2 dp inside their rows, so the eye sees
 * 10 dp above the art, 6 dp between the rows and 8 dp below play.
 *
 * The flanks change with the moment: for the ~15 s after an ad skip, speed
 * becomes "↺ Ad" (tap to hear it) while the status line says "Skipped ad" in
 * matching tertiary; sleep gives way to dismiss once paused with no timer running
 * (there's nothing left to put to sleep). Playback loading is the top hairline
 * plus the status line, and nothing else. The dock in Root.kt owns the
 * navigation bar inset.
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
    val skippedAd = p.recentAdSkipActive
    val sleeping = p.sleepTimerRemainingMs != null
    val sleepLeft = Fmt.sleepCountdown(p.sleepTimerRemainingMs)
    val subtitle = Fmt.deckSubtitle(p, chapter)
    val show = p.feed?.title ?: ep.showTitle
    val fontScale = LocalDensity.current.fontScale

    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth()) {
            if (loading) Hairline(true, null, track = MaterialTheme.colorScheme.surfaceContainerHighest)
            else ProgressHairline(pos, dur)
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                BoxWithConstraints(Modifier.widthIn(max = DockMaxWidth).fillMaxWidth()) {
                    val m = DeckMetrics.of(maxWidth.value)
                    Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 6.dp)) {
                        DeckInfo(a, ep, show, p.feed?.imageUrl, subtitle, remaining, loading, skippedAd)
                        Spacer(Modifier.height(2.dp))
                        Row(Modifier.fillMaxWidth().height(ControlsHeight), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.CenterStart) {
                                SpeedOrAd(a, p.speed, skippedAd, m.adIconFits(fontScale))
                            }
                            DeckTransport(a, playing, m)
                            Row(
                                Modifier.weight(1f).fillMaxHeight(),
                                horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically,
                            ) {
                                // Weighted, so dismiss is measured first and always keeps its target.
                                if (!canDismiss || sleeping) SleepButton(
                                    a, sleepLeft, m.sleepStacked(sleepLeft, canDismiss, fontScale), m.tight, end = if (canDismiss) 0.dp else DeckEdge,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (canDismiss) DismissButton(a, if (sleeping) m.dismissWidth.dp else DeckTouch)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * What's playing: art, title, one live line, time left. The whole row opens the
 * full player; its ripple is a rounded plate 4 dp in from the deck's edges.
 */
@Composable
private fun DeckInfo(
    a: Actions, ep: Episode, show: String, showArt: String?, subtitle: String, remaining: String, loading: Boolean, skippedAd: Boolean,
) = Row(
    Modifier.fillMaxWidth().padding(horizontal = 4.dp).clip(RoundedCornerShape(12.dp))
        .clickable(role = Role.Button, onClickLabel = "Open player") { a.vm.overlay = Overlay.Player }
        .heightIn(min = 52.dp).padding(horizontal = DeckEdge - 4.dp, vertical = 2.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Artwork(ep.imageUrl, show, Modifier.size(48.dp), shape = RoundedCornerShape(10.dp), fallbackUrl = showArt)
    Spacer(Modifier.width(12.dp))
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            ep.title, style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp, lineHeight = 20.sp).opticallyCentred(),
            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Text(
            subtitle, style = MaterialTheme.typography.bodySmall.opticallyCentred(),
            color = when {
                loading -> MaterialTheme.colorScheme.primary
                skippedAd -> MaterialTheme.colorScheme.tertiary // pairs with the "↺ Ad" pill below
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    if (remaining.isNotEmpty() && !loading) {
        Spacer(Modifier.width(12.dp))
        Text(
            remaining, style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum").opticallyCentred(),
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
        )
    }
}

/** −10, ⏯, +30: the same width whatever is playing, so it stays centred between the flanks. */
@Composable
private fun DeckTransport(a: Actions, playing: Boolean, m: DeckMetrics) = Row(
    Modifier.fillMaxHeight(), horizontalArrangement = Arrangement.spacedBy(m.gap.dp), verticalAlignment = Alignment.CenterVertically,
) {
    DeckIconButton(Icons.Rounded.Replay10, "Back 10 seconds", 30.dp, MaterialTheme.colorScheme.onSurface) { a.tick(); a.c.skipBackward(10_000L) }
    PlayPauseButton(a, playing, m.playWidth.dp)
    DeckIconButton(Icons.Rounded.Forward30, "Forward 30 seconds", 30.dp, MaterialTheme.colorScheme.onSurface) { a.tick(); a.c.skipForward(30_000L) }
}

/** The speed pill, which turns into "↺ Ad" while an ad that was just skipped can still be played. */
@Composable
private fun SpeedOrAd(a: Actions, speed: Float, skippedAd: Boolean, adIcon: Boolean) {
    AnimatedContent(
        targetState = skippedAd,
        modifier = Modifier.fillMaxHeight(),
        transitionSpec = {
            (fadeIn(tween(160)) + scaleIn(tween(160), initialScale = 0.92f)) togetherWith fadeOut(tween(90)) using SizeTransform(clip = false)
        },
        contentAlignment = Alignment.CenterStart,
        label = "speed or ad",
    ) { offerAd ->
        if (offerAd) DeckPill(
            "Ad", "Play skipped ad", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer,
            align = Alignment.CenterStart, start = DeckEdge, icon = if (adIcon) Icons.Rounded.Replay else null,
        ) { a.tick(); a.c.undoLastAdSkip() }
        else DeckPill(
            Fmt.speed(speed), "Playback speed, ${Fmt.speed(speed)}",
            MaterialTheme.colorScheme.surfaceContainerHighest, MaterialTheme.colorScheme.onSurfaceVariant,
            align = Alignment.CenterStart, start = DeckEdge,
        ) { a.tick(); a.vm.overlay = Overlay.SpeedPicker }
    }
}

/**
 * Sleep timer: a bare moon, or a tonal pill counting down while one runs.
 * [stacked] puts the countdown under the moon, for a flank too narrow for the
 * pill (a cover screen also holding dismiss, or large text). [end] is the space
 * right of the pill; the bare moon needs none, see [DeckIconButton]. [tight]
 * trims the pill's padding to fit half a Fold.
 */
@Composable
private fun SleepButton(a: Actions, left: String, stacked: Boolean, tight: Boolean, end: Dp, modifier: Modifier) {
    val open: () -> Unit = { a.tick(); a.vm.overlay = Overlay.SleepTimer }
    val description = if (left.isEmpty()) "Sleep timer" else "Sleep timer, $left left"
    val align = if (end > 0.dp) Alignment.CenterEnd else Alignment.Center
    when {
        left.isEmpty() -> DeckIconButton(
            Icons.Rounded.Bedtime, description, 24.dp, MaterialTheme.colorScheme.onSurfaceVariant, modifier, onClick = open,
        )
        stacked -> DeckTarget(description, align, modifier, end = end, onClick = open) { touch ->
            Column(
                Modifier.clip(RoundedCornerShape(8.dp)).indication(touch, LocalIndication.current),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Icon(Icons.Rounded.Bedtime, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Text(
                    left, style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum").opticallyCentred(),
                    color = MaterialTheme.colorScheme.primary, maxLines = 1, softWrap = false,
                )
            }
        }
        else -> DeckPill(
            left, description, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer,
            align = align, modifier = modifier, end = end, icon = Icons.Rounded.Bedtime, tight = tight, onClick = open,
        )
    }
}

/** The × has more air in its 24 dp box than the moon does; 1 dp right puts both on the same edge. */
@Composable
private fun DismissButton(a: Actions, width: Dp) = DeckIconButton(
    Icons.Rounded.Close, "Dismiss player", 24.dp, MaterialTheme.colorScheme.onSurfaceVariant, Modifier.offset(x = 1.dp), width,
) { a.tick(); a.c.dismissMiniPlayer() }

/**
 * A bare glyph centred in a 48 dp wide target the full height of the row, with
 * a round ripple. Flush with the deck's edge, a 24 dp glyph's box ends 12 dp
 * in, and its own ~4 dp margin lands the visible shape on [DeckEdge].
 */
@Composable
private fun DeckIconButton(
    icon: ImageVector, description: String, size: Dp, tint: Color, modifier: Modifier = Modifier, width: Dp = DeckTouch, onClick: () -> Unit,
) {
    val touch = remember { MutableInteractionSource() }
    Box(
        modifier.width(width).fillMaxHeight()
            .clickable(interactionSource = touch, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(width).clip(CircleShape).indication(touch, LocalIndication.current), contentAlignment = Alignment.Center) {
            Icon(icon, description, Modifier.size(size), tint = tint)
        }
    }
}

/**
 * A touch target the full height of the row and at least 48 dp wide. [start]
 * and [end] inset what's drawn, not what's tappable, so a pill can line up with
 * the row above while its target runs to the deck's edge. [content] draws the ripple.
 */
@Composable
private fun DeckTarget(
    description: String, align: Alignment, modifier: Modifier = Modifier, start: Dp = 0.dp, end: Dp = 0.dp,
    onClick: () -> Unit, content: @Composable (MutableInteractionSource) -> Unit,
) {
    val touch = remember { MutableInteractionSource() }
    Box(
        modifier.fillMaxHeight().widthIn(min = DeckTouch)
            .clickable(interactionSource = touch, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
            .padding(start = start, end = end),
        contentAlignment = align,
    ) { content(touch) }
}

/** A 36 dp pill centred in a [DeckTarget]; [tight] takes 6 dp off its chrome (see [DeckMetrics]). */
@Composable
private fun DeckPill(
    text: String, description: String, container: Color, content: Color, align: Alignment,
    modifier: Modifier = Modifier, start: Dp = 0.dp, end: Dp = 0.dp, icon: ImageVector? = null, tight: Boolean = false, onClick: () -> Unit,
) = DeckTarget(description, align, modifier, start, end, onClick) { touch ->
    Row(
        Modifier.height(36.dp).widthIn(min = 48.dp).clip(CircleShape).background(container)
            .indication(touch, LocalIndication.current).padding(horizontal = if (tight) 8.dp else 10.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(if (tight) 15.dp else 16.dp), tint = content)
            Spacer(Modifier.width(if (tight) 3.dp else 4.dp))
        }
        Text(
            text, style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum").opticallyCentred(),
            color = content, maxLines = 1, softWrap = false,
        )
    }
}

/** 2 dp progress along the deck's top edge; position is read in the draw phase only. */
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
 * ⏸/▶ as a filled 64 × 52 dp pill (56 wide on half a Fold) in a target the full height of the row.
 * The glyph is what a tap does *now*.
 * Loading progress is owned exclusively by the deck's single 2 dp hairline + status text.
 */
@Composable
private fun PlayPauseButton(a: Actions, playing: Boolean, width: Dp) {
    // The whole box takes the tap; only the pill inside it ripples.
    val touch = remember { MutableInteractionSource() }
    Box(
        Modifier.width(width).fillMaxHeight()
            .clickable(interactionSource = touch, indication = null, role = Role.Button) { a.togglePlayPause() },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(width = width, height = PlayHeight).clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
                .indication(touch, LocalIndication.current),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (playing) "Pause" else "Play",
                Modifier.size(30.dp), tint = MaterialTheme.colorScheme.onPrimary,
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
    var speedSheetOpen by remember { mutableStateOf(false) }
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
                                    onOpenSpeed = { speedSheetOpen = true },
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
                                onOpenSpeed = { speedSheetOpen = true },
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
    if (speedSheetOpen) {
        SpeedSheet(a = a, p = p, onDismiss = { speedSheetOpen = false })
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
                    // The engine's label names its detector ("reservoir-free runs"); people just need to know what a tap plays.
                    label = { Text("Play skipped ad") },
                    leadingIcon = { Icon(Icons.Rounded.Replay, null, Modifier.size(18.dp)) },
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

/** Every speed as a 48 dp chip, the current one filled; shared by [SpeedSheet] and the defaults for all shows. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SpeedChips(speed: Float, modifier: Modifier = Modifier, onPick: (Float) -> Unit) = FlowRow(
    modifier = modifier.fillMaxWidth().selectableGroup(),
    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    verticalArrangement = Arrangement.spacedBy(8.dp),
) {
    val shape = RoundedCornerShape(12.dp)
    for (s in SPEEDS) {
        val current = abs(s - speed) < 0.01f
        Box(
            Modifier.widthIn(min = 64.dp).heightIn(min = 48.dp).clip(shape)
                .background(if (current) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                .border(1.dp, if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, shape)
                .selectable(selected = current, role = Role.RadioButton) { onPick(s) }
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                Fmt.speed(s), style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"), maxLines = 1,
                fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium,
                color = if (current) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** [SpeedSheet] opened from the player deck, over any screen; gone if the player is. */
@Composable
internal fun SpeedOverlay(a: Actions) {
    val p by a.c.playbackState.collectAsState()
    val ended = p.episode == null
    LaunchedEffect(ended) { if (ended) a.dismiss() }
    if (!ended) SpeedSheet(a = a, p = p, onDismiss = { a.dismiss() })
}

/**
 * Playback speed picker. The chip in the header says what a tap changes: the
 * default for all shows, or only this show once "Only for …" is on. It stays
 * open, so speed can be nudged and its scope switched in one visit.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SpeedSheet(a: Actions, p: PlaybackStateUi, onDismiss: () -> Unit) {
    val defaults by a.c.showDefaults.collectAsState()
    val ep = p.episode
    val onlyThisShow = ep != null && p.isSpeedCustomForShow

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 12.dp),
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Speed, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(12.dp))
                Text(
                    "Playback speed · ${Fmt.speed(p.speed)}", style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = CircleShape,
                    color = if (onlyThisShow) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = if (onlyThisShow) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                ) {
                    Text(
                        if (onlyThisShow) "This show" else "All shows", style = MaterialTheme.typography.labelMedium, maxLines = 1,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            SpeedChips(p.speed, Modifier.padding(horizontal = 24.dp)) { s ->
                a.tick()
                if (ep != null && p.isSpeedCustomForShow) a.c.setShowPlaybackSpeed(ep.feedId, s)
                else a.c.setGlobalPlaybackSpeed(s)
            }
            if (ep != null) {
                val show = (p.feed?.title ?: ep.showTitle).ifBlank { "this show" }
                HorizontalDivider(Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 4.dp), color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    Modifier.fillMaxWidth()
                        .toggleable(value = onlyThisShow, role = Role.Switch) { on ->
                            a.tick()
                            a.c.setShowPlaybackSpeed(ep.feedId, if (on) p.speed else null)
                        }
                        .heightIn(min = 56.dp).padding(horizontal = 24.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Only for $show", style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(
                            if (onlyThisShow) "Default is ${Fmt.speed(defaults.playbackSpeed)}" else "Leave off to update all shows",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = onlyThisShow, onCheckedChange = null)
                }
            }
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
    onOpenSpeed: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
        AssistChip(
            onClick = { a.tick(); onOpenSpeed() },
            label = { Text(Fmt.speed(p.speed)) },
            leadingIcon = { Icon(Icons.Rounded.Speed, "Playback speed", Modifier.size(18.dp)) },
        )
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
