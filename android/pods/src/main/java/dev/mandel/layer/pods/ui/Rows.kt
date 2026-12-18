package dev.mandel.layer.pods.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.OfflineBolt
import androidx.compose.material.icons.filled.OfflinePin
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed

/** A show in List mode (and in search): art, title, activity line, unplayed count. Tap opens it. */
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
        if (n > 0) CountBadge(n)
    }
}

@Composable
fun CountBadge(n: Int, modifier: Modifier = Modifier, onArt: Boolean = false) = Text(
    if (n > 99) "99+" else n.toString(),
    style = if (onArt) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
    fontWeight = FontWeight.SemiBold,
    color = if (onArt) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer,
    maxLines = 1, textAlign = TextAlign.Center,
    modifier = modifier
        .background(if (onArt) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(50))
        .padding(horizontal = if (onArt) 6.dp else 7.dp, vertical = if (onArt) 1.dp else 2.dp),
)

/** Play/pause glyph inside a progress ring: how far in, and what a tap does. */
@Composable
fun PlayRing(fraction: Float, playing: Boolean, size: Dp = 36.dp) {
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

/**
 * Whether an episode plays offline, and why: a bolt for Smart Cache (tap to
 * keep it for good), a pinned check for a download you chose, a ring while
 * downloading, nothing when it streams.
 */
@Composable
fun OfflineBadge(ep: Episode, onPin: (() -> Unit)?) {
    when {
        ep.downloadState == DownloadState.DOWNLOADING || ep.downloadState == DownloadState.QUEUED ->
            Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(progress = { ep.downloadProgress }, modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            }
        ep.isAutoCached -> Box(
            Modifier.size(28.dp).clip(CircleShape)
                .then(if (onPin != null) Modifier.clickable(onClickLabel = "Keep download", onClick = onPin) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.OfflineBolt, "Auto-cached by Smart Cache", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.tertiary)
        }
        ep.downloadState == DownloadState.DOWNLOADED -> Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.OfflinePin, "Downloaded", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        }
        else -> {}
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
        description = "${ep.title}, $subtitle, ${Fmt.offline(ep)}",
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
        OfflineBadge(ep, onPin = if (selecting) null else ({ a.pin(ep) }))
        Spacer(Modifier.width(6.dp))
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
