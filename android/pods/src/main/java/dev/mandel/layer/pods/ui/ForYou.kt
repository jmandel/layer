package dev.mandel.layer.pods.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.OfflineBolt
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.mandel.layer.pods.model.PredictedEpisode
import dev.mandel.layer.pods.model.PredictionsState

/**
 * For You: what the on-device predictor thinks you'll play next, best first.
 * Tap opens the episode, ▶ plays at once; the bolt/pin says it's ready
 * offline; long-press has "Keep download" and "Not now" (which teaches the predictor).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ForYouPane(
    a: Actions,
    p: PredictionsState,
    refreshing: Boolean,
    now: Long,
    bottom: PaddingValues,
    onRefresh: () -> Unit = { a.tick(); a.c.refreshLikelyUpdated() },
    detail: Screen? = null,
) {
    val playing = rememberNowPlaying(a.c)
    val pullState = rememberPullToRefreshState()
    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = onRefresh,
        state = pullState,
        indicator = {
            if (!refreshing) {
                PullToRefreshDefaults.Indicator(
                    state = pullState,
                    isRefreshing = false,
                    modifier = Modifier.align(Alignment.TopCenter),
                )
            }
        },
    ) {
        LazyColumn(state = a.vm.forYouList, contentPadding = bottom, modifier = Modifier.fillMaxSize()) {
            if (p.predictions.isEmpty()) item(key = "empty", contentType = "empty") {
                PaneState(
                    title = if (refreshing) "Updating suggestions…" else "Nothing to suggest yet",
                    subtitle = "Pods learns on this phone from what you play and when. Listen to a few episodes and your next ones show up here.",
                    modifier = Modifier.fillMaxWidth().fillParentMaxHeight(0.65f),
                    spinner = refreshing,
                )
            }
            items(p.predictions, key = { "p-" + it.episode.mediaId }, contentType = { "prediction" }) { pe ->
                val ep = pe.episode
                val current = playing.isCurrent(ep)
                PredictionRow(
                    a, pe, current, current && playing.playing, current && playing.loading, ep.progressFraction, Modifier.animateItem(),
                    active = detail == Screen.EpisodeDetail(ep.feedId, ep.id),
                )
            }
            if (p.predictions.isNotEmpty()) item(key = "hint", contentType = "hint") {
                Text(
                    "Ranked on this phone from what you play and when. Long-press for Keep or Not now.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
    }
}

@Composable
private fun PredictionRow(
    a: Actions, p: PredictedEpisode, current: Boolean, playing: Boolean, loading: Boolean, fraction: Float, modifier: Modifier, active: Boolean,
) {
    val ep = p.episode
    val reasonColor = MaterialTheme.colorScheme.primary
    val show = p.feed.title.ifBlank { ep.showTitle }
    val styled = buildAnnotatedString {
        if (p.reason.isNotBlank()) {
            withStyle(SpanStyle(color = reasonColor, fontWeight = FontWeight.Medium)) { append(p.reason.trim()) }
            if (show.isNotBlank() && show != p.reason.trim()) append(" · ")
        }
        if (show != p.reason.trim()) append(show)
    }
    TwoLineRow(
        title = ep.title, subtitle = Fmt.predictionLine(p), subtitleStyled = styled, modifier = modifier, active = active,
        description = "${ep.title}, ${Fmt.predictionLine(p)}, ${Fmt.offline(ep)}",
        onClick = { a.openEpisode(ep.feedId, ep.id, besideHome = true) },
        onLongClick = { a.episodeSheet(ep, fromShow = false, predicted = true) },
        onClickLabel = "Open episode",
        leading = { m -> Artwork(ep.imageUrl, show, m, fallbackUrl = p.feed.imageUrl) },
    ) {
        EpisodeDownloadControl(
            ep, interactive = true,
            onCancel = { a.cancelDownload(ep) }, onRetry = { a.tick(); a.c.retryDownload(ep.feedId, ep.id) },
        )
        if (current) LiveRowPlayButton(a, ep, playing, loading)
        else RowPlayButton(fraction, playing, loading, ep.title) { a.play(ep) }
    }
}

/** "14 cached · 1.8 / 5 GB" in the controls row ([short]: "1.8 / 5 GB"); one tap opens Smart Cache settings. 48 dp touch target. */
@Composable
fun CachePill(p: PredictionsState, modifier: Modifier = Modifier, short: Boolean = false, onClick: () -> Unit) {
    val s = p.cacheStatus
    val text = if (short) Fmt.cachePillShort(s) else Fmt.cachePill(s)
    val spoken = Fmt.cachePill(s)
    Box(
        modifier.heightIn(min = 48.dp).widthIn(min = 48.dp)
            .clip(CircleShape)
            .clickable(onClickLabel = "Smart Cache settings", onClick = onClick)
            .semantics { contentDescription = "Smart Cache, $spoken" },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.height(42.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(start = 10.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (s.isRunning) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            else Icon(
                Icons.Rounded.OfflineBolt, null, Modifier.size(18.dp),
                tint = if (s.enabled) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(6.dp))
            Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
