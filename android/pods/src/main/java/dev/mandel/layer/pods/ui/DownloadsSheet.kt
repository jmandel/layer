package dev.mandel.layer.pods.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.pods.model.DownloadQueueItem
import dev.mandel.layer.pods.model.DownloadsActivityState

/** The last activity worth drawing, kept out of snapshot state: it only changes along with the live value. */
private class LastActivity(var state: DownloadsActivityState)

/**
 * One 48 dp line above the player deck while anything is downloading, queued
 * or failed: what's happening and a way in ([DownloadsSheet]). Its 2 dp top
 * hairline is the only indicator for the whole batch, and moves only while
 * bytes do: waiting downloads get a still clock and the reason. It has its own
 * subscription, so progress ticks redraw the strip alone, and it keeps its last
 * words while the dock slides it shut. The dock owns the navigation bar inset.
 */
@Composable
fun DownloadStatusStrip(a: Actions, modifier: Modifier = Modifier) {
    val live by a.c.downloadsState.collectAsState()
    val last = remember { LastActivity(live) }
    if (live.hasActivity) last.state = live
    val s = last.state
    val busy = s.activeCount > 0
    val waiting = !busy && s.queuedCount > 0
    val tone = when {
        busy -> MaterialTheme.colorScheme.primary
        waiting -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.error
    }
    val words = if (busy || waiting) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
    val style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum")
    Column(
        modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(role = Role.Button, onClickLabel = "Show downloads") { a.vm.overlay = Overlay.Downloads },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Hairline(
            active = busy, fraction = s.overallFraction.takeIf { it > 0f },
            track = if (busy) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainerHigh,
        )
        // Same centred column as the player deck below. The chevron's own margin puts its point 16 dp from the edge.
        Row(
            Modifier.widthIn(max = DockMaxWidth).fillMaxWidth().heightIn(min = 46.dp).padding(start = 16.dp, end = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PodsIcon(downloadsIcon(s), null, Modifier.size(18.dp), tint = tone)
            Spacer(Modifier.width(10.dp))
            // Two texts, so a long show name gives way and the percent never does.
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    Fmt.downloadStripLead(s), style = style, color = words,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                )
                val percent = Fmt.downloadStripPercent(s)
                if (percent.isNotEmpty()) Text(" · $percent", style = style, color = words, maxLines = 1)
            }
            Spacer(Modifier.width(8.dp))
            PodsIcon(PodsIcons.ChevronRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Moving, waiting, or only failures left. */
@DrawableRes
internal fun downloadsIcon(s: DownloadsActivityState): Int = when {
    s.activeCount > 0 -> PodsIcons.Downloading
    s.queuedCount > 0 -> PodsIcons.Schedule
    else -> PodsIcons.ErrorOutline
}

/**
 * Everything downloading, queued and failed, each with its one-tap way out.
 * Rows open the episode page; only the buttons act. Every action shows at once
 * as the list changing (no snackbar: it would sit behind the scrim), and the
 * sheet closes itself when nothing is left.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsSheet(a: Actions) {
    val s by a.c.downloadsState.collectAsState()
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    LaunchedEffect(s.hasActivity) { if (!s.hasActivity) a.dismiss() }
    if (!s.hasActivity) return

    ModalBottomSheet(onDismissRequest = { a.dismiss() }, sheetState = sheet) {
        Column(Modifier.fillMaxWidth()) {
            SheetHeader(a, s)
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                if (s.active.isNotEmpty()) {
                    item(key = "h-active", contentType = "header") { SectionHeader("Downloading", s.active.size) }
                    items(s.active, key = { it.mediaId }, contentType = { "active" }) { ActiveRow(a, it, Modifier.animateItem()) }
                }
                if (s.queued.isNotEmpty()) {
                    item(key = "h-queued", contentType = "header") { SectionHeader(Fmt.waitLabel(s), s.queued.size) }
                    items(s.queued, key = { it.mediaId }, contentType = { "queued" }) { QueuedRow(a, it, Modifier.animateItem()) }
                }
                if (s.failed.isNotEmpty()) {
                    item(key = "h-failed", contentType = "header") {
                        SectionHeader("Failed", s.failed.size) {
                            // On its own, Failed is the whole sheet and the header above has these two.
                            if (s.activeAndQueuedCount > 0) {
                                TextButton(onClick = { a.tick(); a.c.retryAllFailedDownloads() }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Retry all") }
                                TextButton(
                                    onClick = { a.tick(); a.c.dismissAllFailedDownloads() }, modifier = Modifier.heightIn(min = 48.dp),
                                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                                ) { Text("Dismiss all") }
                            }
                        }
                    }
                    items(s.failed, key = { it.mediaId }, contentType = { "failed" }) { FailedRow(a, it, Modifier.animateItem()) }
                }
                item(key = "end", contentType = "end") { Spacer(Modifier.navigationBarsPadding().height(12.dp)) }
            }
        }
    }
}

/** Title over the batch summary (stacked, so neither truncates at 360 dp), with the action for the whole list. */
@Composable
private fun SheetHeader(a: Actions, s: DownloadsActivityState) {
    Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Downloads", style = MaterialTheme.typography.titleLarge, maxLines = 1, modifier = Modifier.semantics { heading() })
            Text(
                Fmt.downloadsSheetHeader(s), style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = if (s.activeAndQueuedCount > 0) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            )
        }
        Spacer(Modifier.width(8.dp))
        if (s.activeAndQueuedCount > 0) {
            TextButton(
                onClick = { a.tick(); a.c.cancelAllDownloads() }, modifier = Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text("Cancel all") }
        } else {
            TextButton(
                onClick = { a.tick(); a.c.dismissAllFailedDownloads() }, modifier = Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
            ) { Text("Dismiss") }
            Spacer(Modifier.width(4.dp))
            FilledTonalButton(onClick = { a.tick(); a.c.retryAllFailedDownloads() }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Retry all") }
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun SectionHeader(title: String, count: Int, actions: @Composable RowScope.() -> Unit = {}) = Row(
    Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(start = 24.dp, end = 12.dp, top = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Text(
        "$title · ${Fmt.count(count)}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.weight(1f).semantics { heading() },
    )
    actions()
}

@Composable
private fun ActiveRow(a: Actions, item: DownloadQueueItem, modifier: Modifier) = ItemRow(
    a, item, 44.dp, modifier,
    details = {
        Quiet(item.feedTitle)
        Spacer(Modifier.height(6.dp))
        DownloadBar(item.progress)
        Spacer(Modifier.height(4.dp))
        Text(
            Fmt.downloadItemProgress(item), style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
        )
    },
) {
    IconButton(onClick = { a.tick(); a.c.cancelDownload(item.feedId, item.episodeId) }, modifier = Modifier.size(48.dp)) {
        PodsIcon(PodsIcons.Close, "Cancel download", tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun QueuedRow(a: Actions, item: DownloadQueueItem, modifier: Modifier) = ItemRow(
    a, item, 40.dp, modifier,
    details = {
        // The tag keeps its place; a long show name gives way.
        Row(verticalAlignment = Alignment.CenterVertically) {
            Quiet(item.feedTitle, Modifier.weight(1f, fill = false))
            Quiet((if (item.feedTitle.isBlank()) "" else " · ") + Fmt.downloadOriginTag(item.origin))
        }
    },
) {
    IconButton(onClick = { a.tick(); a.c.cancelDownload(item.feedId, item.episodeId) }, modifier = Modifier.size(48.dp)) {
        PodsIcon(PodsIcons.Close, "Remove from queue", tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun FailedRow(a: Actions, item: DownloadQueueItem, modifier: Modifier) = ItemRow(
    a, item, 40.dp, modifier,
    details = {
        Quiet(item.feedTitle)
        Text(
            Fmt.fetchError(item.error ?: "Download failed"), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
    },
) {
    IconButton(onClick = { a.tick(); a.c.retryDownload(item.feedId, item.episodeId) }, modifier = Modifier.size(48.dp)) {
        PodsIcon(PodsIcons.Refresh, "Retry download", tint = MaterialTheme.colorScheme.primary)
    }
    IconButton(onClick = { a.tick(); a.c.dismissFailedDownload(item.feedId, item.episodeId) }, modifier = Modifier.size(48.dp)) {
        PodsIcon(PodsIcons.Close, "Dismiss failed download", tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Art, episode title over [details], then the row's own buttons. Tapping anywhere else opens the episode. */
@Composable
private fun ItemRow(
    a: Actions, item: DownloadQueueItem, art: Dp, modifier: Modifier,
    details: @Composable ColumnScope.() -> Unit, actions: @Composable RowScope.() -> Unit,
) = Row(
    modifier.fillMaxWidth().heightIn(min = 60.dp)
        .clickable(onClickLabel = "Open episode") { a.openEpisode(item.feedId, item.episodeId) }
        .padding(start = 24.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Artwork(item.imageUrl, item.feedTitle.ifBlank { item.episodeTitle }, Modifier.size(art))
    Spacer(Modifier.width(12.dp))
    Column(Modifier.weight(1f)) {
        Text(
            item.episodeTitle.ifBlank { "Episode" }, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        details()
    }
    Spacer(Modifier.width(4.dp))
    actions()
}

@Composable
private fun Quiet(text: String, modifier: Modifier = Modifier) {
    if (text.isNotBlank()) Text(
        text, modifier = modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

/** One episode's progress as a rounded 4 dp bar; the animated value is read in the draw phase only. */
@Composable
private fun DownloadBar(progress: Float) {
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    val fill = MaterialTheme.colorScheme.primary
    val shown = animateFloatAsState(progress.coerceIn(0f, 1f), tween(250), label = "download")
    Canvas(Modifier.fillMaxWidth().height(4.dp)) {
        val r = CornerRadius(size.height / 2)
        drawRoundRect(track, cornerRadius = r)
        val f = shown.value
        if (f > 0f) drawRoundRect(fill, size = Size((size.width * f).coerceAtLeast(size.height), size.height), cornerRadius = r)
    }
}
