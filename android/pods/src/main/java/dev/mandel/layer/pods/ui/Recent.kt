package dev.mandel.layer.pods.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.mandel.layer.pods.model.RecentEpisode
import dev.mandel.layer.pods.model.RecentState

/** In progress, then played; each keeps the controller's latest-first order. */
fun recentSections(all: List<RecentEpisode>): Pair<List<RecentEpisode>, List<RecentEpisode>> =
    all.partition { !it.episode.played }

/** Recent: what you were listening to, unfinished first. Tap opens the episode, ▶ resumes it. */
@Composable
fun RecentPane(
    a: Actions,
    r: RecentState,
    now: Long,
    bottom: PaddingValues,
    onRefresh: () -> Unit,
    detail: Screen? = null,
) {
    val playing = rememberNowPlaying(a.c)
    val (started, done) = remember(r.episodes) { recentSections(r.episodes) }
    val headers = started.isNotEmpty() && done.isNotEmpty()

    @Composable
    fun RowItem(re: RecentEpisode, modifier: Modifier) {
        val ep = re.episode
        val current = playing.isCurrent(ep)
        RecentRow(
            a = a,
            re = re,
            now = now,
            current = current,
            playing = current && playing.playing,
            loading = current && playing.loading,
            modifier = modifier,
            active = detail == Screen.EpisodeDetail(ep.feedId, ep.id),
        )
    }

    PodsPullToRefresh(refreshing = r.isRefreshing, onRefresh = onRefresh) {
        LazyColumn(state = a.vm.recentList, contentPadding = bottom, modifier = Modifier.fillMaxSize()) {
            // Nothing is drawn until loaded, so the empty state never flashes.
            if (r.loaded && r.episodes.isEmpty()) item(key = "empty", contentType = "empty") {
                PaneState(
                    title = "No recent listens yet",
                    subtitle = "Episodes you start show up here, ready to pick up where you left off.",
                    modifier = Modifier.fillMaxWidth().fillParentMaxHeight(0.65f),
                )
            }
            if (headers) item(key = "h-started", contentType = "header") { RecentHeader("In progress") }
            items(started, key = { "r-" + it.episode.mediaId }, contentType = { "recent" }) { RowItem(it, Modifier.animateItem()) }
            if (headers) item(key = "h-done", contentType = "header") { RecentHeader("Recently played") }
            items(done, key = { "r-" + it.episode.mediaId }, contentType = { "recent" }) { RowItem(it, Modifier.animateItem()) }
        }
    }
}

@Composable
private fun RecentHeader(text: String) = Text(
    text = text,
    style = MaterialTheme.typography.titleSmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier
        .fillMaxWidth()
        .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)
        .semantics { heading() },
)

@Composable
private fun RecentRow(
    a: Actions,
    re: RecentEpisode,
    now: Long,
    current: Boolean,
    playing: Boolean,
    loading: Boolean,
    modifier: Modifier,
    active: Boolean,
) {
    val ep = re.episode
    val show = re.feed.title.ifBlank { ep.showTitle }
    val line = Fmt.recentLine(ep, show, ep.playedAt, now)
    val lead = SpanStyle(color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
    val styled = buildAnnotatedString {
        if (line.lead.isNotBlank()) {
            withStyle(lead) { append(line.lead) }
            if (line.rest.isNotBlank()) append(" · ")
        }
        append(line.rest)
    }
    TwoLineRow(
        title = ep.title,
        subtitle = line.text,
        subtitleStyled = styled,
        modifier = modifier,
        active = active,
        dim = Fmt.playedIdle(ep.played, current, playing, loading),
        starred = ep.starred,
        description = listOf(ep.title, if (ep.starred) "Starred" else "", line.text, Fmt.offline(ep)).filter { it.isNotBlank() }.joinToString(", "),
        onClick = { a.openEpisode(ep.feedId, ep.id, besideHome = true) },
        onLongClick = { a.episodeSheet(ep, fromShow = false, predicted = false) },
        onClickLabel = "Open episode",
        leading = { m -> Artwork(ep.imageUrl, show, m, fallbackUrl = re.feed.imageUrl) },
    ) {
        EpisodeDownloadControl(
            ep,
            interactive = true,
            onCancel = { a.cancelDownload(ep) },
            onRetry = { a.retryDownload(ep) },
        )
        if (current) LiveRowPlayButton(a, ep, playing, loading)
        else RowPlayButton(ep.progressFraction, false, false, ep.title, played = ep.played) { a.play(ep) }
    }
}
