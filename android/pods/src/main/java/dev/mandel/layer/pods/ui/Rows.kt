package dev.mandel.layer.pods.ui

import androidx.annotation.DrawableRes
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.text.HtmlCompat
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.EpisodeDisplayPrefs
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.PodsController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Just what a list row needs from playback: which episode, and whether a tap
 * on its ▶ would pause. Derived, so position ticks (every frame, every 500 ms)
 * never recompose a list; only a change of episode or play state does.
 */
@Immutable
data class NowPlaying(val mediaId: String?, val playing: Boolean, val loading: Boolean) {
    fun isCurrent(ep: Episode) = mediaId == ep.mediaId
}

@Composable
fun rememberNowPlaying(c: PodsController): NowPlaying {
    val p = c.playbackState.collectAsState()
    val now by remember(p) {
        derivedStateOf { p.value.let { NowPlaying(it.episode?.mediaId, it.isPlaying || it.isLoading, Fmt.loading(it)) } }
    }
    return now
}

/** A show in List mode (and in search): art, title, activity line, unplayed count. Tap opens it. */
@Composable
fun ShowRow(a: Actions, f: Feed, now: Long, modifier: Modifier = Modifier, active: Boolean = false) {
    val sub = Fmt.showSubtitle(f, now)
    TwoLineRow(
        title = f.title, subtitle = sub, modifier = modifier, active = active,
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

/**
 * Play/pause glyph inside a progress ring: how far in, and what a tap does. Loading progress lives on the
 * MiniPlayer hairline (One Indicator Per Fact). [played] (and idle): a filled check instead, the row's one
 * "played" mark; a tap still replays.
 */
@Composable
fun PlayRing(fraction: Float, playing: Boolean, size: Dp = 36.dp, loading: Boolean = false, played: Boolean = false) {
    val track = MaterialTheme.colorScheme.outlineVariant
    val fill = MaterialTheme.colorScheme.primary
    if (played && !playing && !loading) {
        Box(Modifier.size(size), contentAlignment = Alignment.Center) {
            PodsIcon(PodsIcons.CheckCircle, null, Modifier.size(size * (26f / 36f)), tint = fill)
        }
        return
    }
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val w = 2.5.dp.toPx()
            val inset = w / 2
            val arcSize = Size(this.size.width - w, this.size.height - w)
            drawArc(track, 0f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(w))
            if (fraction > 0f) drawArc(fill, -90f, 360f * fraction.coerceIn(0f, 1f), false, Offset(inset, inset), arcSize, style = Stroke(w, cap = StrokeCap.Round))
        }
        PodsIcon(if (playing || loading) PodsIcons.Pause else PodsIcons.PlayArrow, null, Modifier.size(size * 0.55f), tint = fill)
    }
}

/**
 * A row's explicit ▶/⏸: a full 48 dp target around the progress ring, so
 * the one thing that makes sound is a deliberate tap (the rest of the row
 * opens the episode page).
 */
@Composable
fun RowPlayButton(fraction: Float, playing: Boolean, loading: Boolean, title: String, played: Boolean = false, onClick: () -> Unit) {
    val action = when {
        playing -> "Pause"
        played && !loading -> "Replay"
        else -> "Play"
    }
    Box(
        Modifier.size(48.dp).clip(CircleShape)
            .clickable(role = Role.Button, onClickLabel = action, onClick = onClick)
            .semantics { contentDescription = "$action $title" },
        contentAlignment = Alignment.Center,
    ) { PlayRing(fraction, playing, loading = loading, played = played) }
}

/**
 * The ring round a cancel ×, the same on rows and the episode page: dashed and
 * still while queued, a filling arc while downloading, and a spin only until
 * the first byte arrives.
 */
@Composable
fun DownloadRing(state: DownloadState, progress: Float, modifier: Modifier) {
    if (state == DownloadState.DOWNLOADING && progress <= 0f) {
        CircularProgressIndicator(modifier = modifier, strokeWidth = 2.dp)
        return
    }
    val queued = state == DownloadState.QUEUED
    val track = if (queued) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.outlineVariant
    val fill = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val w = 2.dp.toPx()
        val inset = w / 2
        val arcSize = Size(size.width - w, size.height - w)
        val dash = if (queued) PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx())) else null
        drawArc(track, 0f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(w, pathEffect = dash))
        if (!queued) drawArc(fill, -90f, 360f * progress.coerceIn(0f, 1f), false, Offset(inset, inset), arcSize, style = Stroke(w, cap = StrokeCap.Round))
    }
}

/**
 * A row's download state and the one thing to do about it: × in a ring cancels
 * a download or a queued one, ⟳ retries a failed one (48 dp targets). Once
 * it's on the phone there is nothing to tap, only a small badge saying why it
 * plays offline: a bolt for Smart Cache, a pinned check for one you chose.
 * Nothing when it streams. Not [interactive] (previews, while selecting): badges only.
 */
@Composable
fun EpisodeDownloadControl(ep: Episode, interactive: Boolean, onCancel: () -> Unit, onRetry: () -> Unit) {
    when (ep.downloadState) {
        DownloadState.DOWNLOADING, DownloadState.QUEUED -> {
            val queued = ep.downloadState == DownloadState.QUEUED
            if (interactive) DownloadTarget("Cancel download", onCancel) {
                DownloadRing(ep.downloadState, ep.downloadProgress, Modifier.size(28.dp))
                PodsIcon(PodsIcons.Close, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (queued) DownloadBadge(PodsIcons.Schedule, "Queued", MaterialTheme.colorScheme.onSurfaceVariant)
            else Box(Modifier.padding(end = 4.dp).size(28.dp), contentAlignment = Alignment.Center) {
                DownloadRing(ep.downloadState, ep.downloadProgress, Modifier.size(18.dp))
            }
        }
        DownloadState.FAILED ->
            if (interactive) DownloadTarget("Retry download", onRetry) {
                PodsIcon(PodsIcons.Refresh, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.error)
            } else DownloadBadge(PodsIcons.ErrorOutline, "Download failed", MaterialTheme.colorScheme.error)
        DownloadState.DOWNLOADED ->
            if (ep.isAutoCached) DownloadBadge(PodsIcons.OfflineBolt, "Auto-cached by Smart Cache", MaterialTheme.colorScheme.tertiary)
            else DownloadBadge(PodsIcons.OfflinePin, "Downloaded", MaterialTheme.colorScheme.primary)
        DownloadState.NONE -> {}
    }
}

@Composable
private fun DownloadTarget(description: String, onClick: () -> Unit, glyph: @Composable () -> Unit) = Box(
    Modifier.size(48.dp).clip(CircleShape)
        .clickable(role = Role.Button, onClick = onClick)
        .semantics { contentDescription = description },
    contentAlignment = Alignment.Center,
) { glyph() }

@Composable
private fun DownloadBadge(@DrawableRes icon: Int, description: String, tint: Color) = Box(
    Modifier.padding(end = 4.dp).size(28.dp), contentAlignment = Alignment.Center,
) { PodsIcon(icon, description, Modifier.size(20.dp), tint = tint) }

/**
 * Live progress ring strictly for the ONE currently-playing row (P6) so non-playing
 * rows never subscribe to position ticks (preserving H2). Quantized to 0.5% steps.
 */
@Composable
fun LiveRowPlayButton(a: Actions, ep: Episode, playing: Boolean, loading: Boolean) {
    val pb = a.c.playbackState.collectAsState()
    val fraction by remember(pb, ep.mediaId, ep.effectiveDurationMs, ep.positionMs) {
        derivedStateOf {
            val p = pb.value
            if (p.episode?.mediaId == ep.mediaId) {
                val d = if (p.durationMs > 0) p.durationMs else ep.effectiveDurationMs
                if (d > 0) ((p.positionMs.toFloat() / d).coerceIn(0f, 1f) * 200f).toInt() / 200f else ep.progressFraction
            } else ep.progressFraction
        }
    }
    // The player knows first that an episode finished; the row knows first when it's marked played mid-play.
    val livePlayed by remember(pb, ep.mediaId) {
        derivedStateOf { pb.value.episode?.let { it.mediaId == ep.mediaId && it.played } == true }
    }
    RowPlayButton(fraction, playing, loading, ep.title, played = livePlayed || ep.played) { a.play(ep) }
}

/**
 * One episode: on a show page, in search, in the archive. Tap opens the
 * episode page; the ▶ button plays (or pauses); long-press is the action sheet.
 * [display] is the global Episode display prefs (number, date, size, art, description lines).
 * Non-[interactive] rows are previews: they draw, but taps do nothing.
 */
@Composable
fun EpisodeRow(
    a: Actions, ep: Episode, feedArt: String?, showTitle: String, now: Long,
    current: Boolean, playing: Boolean,
    display: EpisodeDisplayPrefs = EpisodeDisplayPrefs(),
    subtitle: String = Fmt.episodeMeta(ep, now, display = display),
    selecting: Boolean, selected: Boolean, onSelect: (() -> Unit)?, fromShow: Boolean,
    modifier: Modifier = Modifier,
    interactive: Boolean = true,
    /** A play is in flight (connecting, probing, buffering); like [playing], only counts while [current]. */
    loading: Boolean = false,
    /** Its page is open in the right half. */
    active: Boolean = false,
) {
    val snippet = if (display.descriptionLines > 0) rememberSnippet(ep.summary) else ""
    // The check (and dimming) replaces "Played" in the subtitle, so TalkBack hears it here instead.
    // [playing] and [loading] may be the player's global state: only the current episode's count here.
    val isPlaying = current && playing
    val isLoading = current && loading
    val playedDone = Fmt.playedIdle(ep.played, current, playing, loading)
    TwoLineRow(
        title = ep.title, subtitle = subtitle, modifier = modifier,
        tinted = selected, active = active, dim = playedDone, starred = ep.starred,
        description = listOf(ep.title, if (ep.starred) "Starred" else "", if (ep.played) "Played" else "", subtitle, Fmt.offline(ep))
            .filter { it.isNotBlank() }.joinToString(", "),
        onClick = {
            when {
                !interactive -> {}
                selecting && onSelect != null -> onSelect()
                else -> a.openEpisode(ep.feedId, ep.id, besideHome = !fromShow)
            }
        },
        onLongClick = if (interactive) ({ a.episodeSheet(ep, fromShow) }) else null,
        onClickLabel = if (selecting) "Select" else "Open episode",
        leading = { m ->
            SelectableArt(
                if (display.showEpisodeArt) ep.imageUrl else null, feedArt, showTitle, selected, selecting, m,
                // Selecting starts from long-press → Select, never from a stray tap on the art.
                onSelect.takeIf { interactive && selecting },
            )
        },
        below = if (snippet.isEmpty()) null else ({
            Text(
                snippet, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = display.descriptionLines.coerceIn(1, 3), overflow = TextOverflow.Ellipsis,
            )
        }),
    ) {
        // Cancel and Retry only: "Keep" and "Delete" are on the episode page and the long-press sheet, away from ▶.
        EpisodeDownloadControl(
            ep, interactive = interactive && !selecting,
            onCancel = { a.cancelDownload(ep) }, onRetry = { a.retryDownload(ep) },
        )
        when {
            !interactive -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                PlayRing(ep.progressFraction, playing = isPlaying, loading = isLoading, played = playedDone)
            }
            current -> LiveRowPlayButton(a, ep, isPlaying, isLoading)
            else -> RowPlayButton(ep.progressFraction, false, false, ep.title, played = playedDone) { a.play(ep) }
        }
    }
}

/** Parses HTML snippets off the main thread (H3); plain text & cache hits return synchronously on Frame 0. */
@Composable
fun rememberSnippet(summary: String): String {
    val fast = remember(summary) { Snippets.peek(summary) }
    if (fast != null) return fast
    val parsed by produceState("", summary) {
        value = withContext(Dispatchers.Default) { Snippets.of(summary) }
    }
    return parsed
}

/**
 * Episode descriptions as one plain paragraph for row snippets. Feeds often
 * ship HTML; [HtmlCompat] does the real parsing off-main, once per text (LRU),
 * so scrolling back over rows never re-parses.
 */
object Snippets {
    private val cache = LruCache<String, String>(512)

    /** Memory hit or plain-text fast path (no HTML tags/entities); safe on the main thread. */
    fun peek(summary: String): String? {
        if (summary.isBlank()) return ""
        cache.get(summary)?.let { return it }
        if (summary.indexOf('<') < 0 && summary.indexOf('&') < 0) {
            val clean = summary.replace('\uFFFC', ' ').replace(WS, " ").trim()
            cache.put(summary, clean)
            return clean
        }
        return null
    }

    fun of(summary: String): String {
        if (summary.isBlank()) return ""
        cache.get(summary)?.let { return it }
        val text = if (summary.indexOf('<') >= 0 || summary.indexOf('&') >= 0) {
            HtmlCompat.fromHtml(summary, HtmlCompat.FROM_HTML_MODE_COMPACT).toString()
        } else summary
        // Object-replacement chars stand in for images; whitespace runs (incl. paragraph breaks) become one space.
        val clean = text.replace('\uFFFC', ' ').replace(WS, " ").trim()
        cache.put(summary, clean)
        return clean
    }

    private val WS = Regex("""\s+""")
}

/** Art that turns into a check when selected; while selecting, tapping it toggles. */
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
            PodsIcon(PodsIcons.Check, "Selected", tint = MaterialTheme.colorScheme.onPrimary)
        } else if (selecting) Box(
            Modifier.padding(4.dp).size(16.dp).align(Alignment.TopStart)
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.6f), CircleShape)
                .border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape),
        )
    }
}
