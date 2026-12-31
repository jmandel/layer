package dev.mandel.layer.pods.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.mandel.layer.pods.model.EpisodeAiScore
import dev.mandel.layer.pods.model.PredictedEpisode
import dev.mandel.layer.pods.model.PredictionsState
import kotlinx.coroutines.launch

/**
 * For You: what the on-device predictor (and, when asked for, the taste profile) thinks
 * you'll play next, best first. Tap opens the episode, Play starts it at once. The
 * bolt/pin says it's ready offline; long-press has "Keep download" and "Not now".
 *
 * The order holds still while you're reading (§3): a fresh ranking only takes over
 * while the list rests at its very top; otherwise rows keep their places (updating
 * in place) and a calm "Updated picks" pill offers the new order.
 */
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
    val taste by a.c.tasteProfileState.collectAsState()
    val list = a.vm.forYouList
    val scope = rememberCoroutineScope()

    val fresh = p.predictions
    val freshIds = remember(fresh) { fresh.map { it.episode.mediaId } }
    var shown by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var adoptNext by remember { mutableStateOf(false) }
    val resting by remember(list) {
        derivedStateOf { list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0 && !list.isScrollInProgress }
    }
    LaunchedEffect(freshIds, resting) {
        if (shown.isEmpty() || resting || adoptNext) { shown = freshIds; adoptNext = false }
    }
    val byId = remember(fresh) { fresh.associateBy { it.episode.mediaId } }
    // Kept places first (gone ones drop out), anything new waits at the end until the user asks for the new order.
    val ordered = remember(shown, byId, freshIds) {
        val kept = shown.mapNotNull { byId[it] }
        val keptIds = kept.mapTo(HashSet()) { it.episode.mediaId }
        kept + fresh.filter { it.episode.mediaId !in keptIds }
    }
    val reordered = ordered.map { it.episode.mediaId } != freshIds
    val offerUpdate = (reordered || taste.hasPendingRankingUpdate) && fresh.isNotEmpty()

    PodsPullToRefresh(refreshing = refreshing, onRefresh = onRefresh) {
        LazyColumn(state = list, contentPadding = bottom, modifier = Modifier.fillMaxSize()) {
            if (fresh.isEmpty()) item(key = "empty", contentType = "empty") {
                val cs = p.cacheStatus
                when {
                    cs.isRunning -> PaneState(
                        title = "Filling Smart Cache…",
                        subtitle = cs.currentTitle?.takeIf { it.isNotBlank() }
                            ?: "Downloading your top picks for offline playback.",
                        modifier = Modifier.fillMaxWidth().fillParentMaxHeight(0.65f),
                        spinner = true,
                    )
                    !cs.enabled -> PaneState(
                        title = "Smart Cache is off",
                        subtitle = "Turn it on to download picks on unmetered Wi-Fi while charging.",
                        modifier = Modifier.fillMaxWidth().fillParentMaxHeight(0.65f),
                        action = "Smart Cache settings",
                        primary = true,
                        onAction = { a.tick(); a.appSettings(focusSmartCache = true) },
                    )
                    else -> PaneState(
                        title = "No cached picks yet",
                        subtitle = cs.lastError ?: "Fill now on unmetered Wi-Fi, or let Pods fill automatically while charging.",
                        modifier = Modifier.fillMaxWidth().fillParentMaxHeight(0.65f),
                        action = "Fill Smart Cache",
                        primary = true,
                        onAction = { a.tick(); a.c.runPredictiveCacheNow() },
                    )
                }
            }
            items(ordered, key = { "p-" + it.episode.mediaId }, contentType = { "prediction" }) { pe ->
                val ep = pe.episode
                val current = playing.isCurrent(ep)
                PredictionRow(
                    a, pe, current, current && playing.playing, current && playing.loading, Modifier.animateItem(),
                    active = detail == Screen.EpisodeDetail(ep.feedId, ep.id),
                )
            }
            if (fresh.isNotEmpty()) item(key = "hint", contentType = "hint") {
                Text(
                    "Picks include queued and downloading episodes. A bolt or pin means ready offline.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
        // Floats over the list (never inserted into it), just under the header, so nothing moves under the thumb.
        AnimatedVisibility(
            visible = offerUpdate,
            enter = fadeIn() + slideInVertically { -it / 2 },
            exit = fadeOut() + slideOutVertically { -it / 2 },
            modifier = Modifier.align(Alignment.TopCenter).padding(top = bottom.calculateTopPadding() + 4.dp),
        ) {
            UpdatedPicksPill {
                a.tick()
                if (taste.hasPendingRankingUpdate) { adoptNext = true; a.c.applyPendingTasteRanking() }
                shown = freshIds
                scope.launch { list.animateScrollToItem(0) }
            }
        }
    }
}

/** "Updated picks": the one way a new order arrives while you're reading. */
@Composable
private fun UpdatedPicksPill(onClick: () -> Unit) = Box(
    Modifier.heightIn(min = 48.dp).clip(CircleShape)
        .clickable(role = Role.Button, onClickLabel = "Show updated picks", onClick = onClick)
        .semantics { liveRegion = LiveRegionMode.Polite },
    contentAlignment = Alignment.Center,
) {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer, shadowElevation = 3.dp) {
        Row(Modifier.height(40.dp).padding(start = 12.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            PodsIcon(PodsIcons.Refresh, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
            Spacer(Modifier.width(8.dp))
            Text("Updated picks", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}

/**
 * One prediction in the same two-line geometry as every row. The second line is the reason:
 * the AI's rationale when it has one ("AI · Matches your systems interests", or "On device · …"
 * when the local model scored it), otherwise the predictor's own reason, then the show.
 */
@Composable
private fun PredictionRow(
    a: Actions, p: PredictedEpisode, current: Boolean, playing: Boolean, loading: Boolean, modifier: Modifier, active: Boolean,
) {
    val ep = p.episode
    val reasonColor = MaterialTheme.colorScheme.primary
    val show = p.feed.title.ifBlank { ep.showTitle }
    val line = Fmt.predictionReason(p)
    val styled = buildAnnotatedString {
        if (line.lead.isNotBlank()) {
            withStyle(SpanStyle(color = reasonColor, fontWeight = FontWeight.Medium)) { append(line.lead) }
            if (line.rest.isNotBlank()) append(" · ")
        }
        append(line.rest)
    }
    TwoLineRow(
        title = ep.title, subtitle = line.plain, subtitleStyled = styled, modifier = modifier, active = active, starred = ep.starred,
        description = listOf(ep.title, if (ep.starred) "Starred" else "", line.plain, show, Fmt.offline(ep)).filter { it.isNotBlank() }.distinct().joinToString(", "),
        onClick = { a.openEpisode(ep.feedId, ep.id, besideHome = true) },
        onLongClick = { a.episodeSheet(ep, fromShow = false, predicted = true) },
        onClickLabel = "Open episode",
        leading = { m -> Artwork(ep.imageUrl, show, m, fallbackUrl = p.feed.imageUrl) },
    ) {
        EpisodeDownloadControl(
            ep, interactive = true,
            onCancel = { a.cancelDownload(ep) }, onRetry = { a.retryDownload(ep) },
        )
        if (current) LiveRowPlayButton(a, ep, playing, loading)
        else RowPlayButton(0f, false, false, ep.title, played = ep.played) { a.play(ep) }
    }
}

/** The second line of a prediction: [lead] in the accent colour, then [rest]. */
data class PredictionReason(val lead: String, val rest: String) {
    val plain: String get() = listOf(lead, rest).filter { it.isNotBlank() }.joinToString(" · ")
}

/** Builds a [PredictionReason]; pure, so it's unit-tested. */
fun Fmt.predictionReason(p: PredictedEpisode): PredictionReason {
    val show = p.feed.title.ifBlank { p.episode.showTitle }.trim()
    val rationale = p.aiRationale?.trim()?.trimEnd('.')?.takeIf { it.isNotEmpty() }
    if (rationale != null) {
        val lead = if (p.aiSource == EpisodeAiScore.SOURCE_LOCAL) "On device" else "AI"
        return PredictionReason(lead, listOf(rationale, show).filter { it.isNotBlank() }.distinct().joinToString(" · "))
    }
    val reason = p.reason.trim()
    return if (reason.isBlank() || reason == show) PredictionReason("", show) else PredictionReason(reason, show)
}

/** The For You header's way into the taste profile: a 42 dp pill in a 48 dp target, beside the Smart Cache pill. */
@Composable
fun TasteProfileButton(modifier: Modifier = Modifier, onClick: () -> Unit) = Box(
    modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).clip(CircleShape)
        .clickable(role = Role.Button, onClickLabel = "Open taste profile", onClick = onClick),
    contentAlignment = Alignment.Center,
) {
    Row(
        Modifier.height(42.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(start = 10.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PodsIcon(PodsIcons.Taste, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(6.dp))
        Text("Taste profile", style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Count the actual list, including pins and active downloads. Storage belongs to Smart Cache. */
@Composable
fun CachePill(p: PredictionsState, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val s = p.cacheStatus
    val text = Fmt.cachePill(s, p.predictions.size)
    Box(
        modifier.heightIn(min = 48.dp).widthIn(min = 48.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClickLabel = "Smart Cache settings", onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.height(42.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(start = 10.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (s.isRunning && p.predictions.isNotEmpty()) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            else PodsIcon(
                PodsIcons.OfflineBolt, null, Modifier.size(18.dp),
                tint = if (s.enabled) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(6.dp))
            Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
