package dev.mandel.layer.pods.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.EpisodeQuote
import dev.mandel.layer.pods.model.EpisodeTranscriptUi
import dev.mandel.layer.pods.model.TranscriptGap
import dev.mandel.layer.pods.model.TranscriptLayerReadiness
import dev.mandel.layer.pods.model.TranscriptParagraph
import dev.mandel.layer.pods.model.TranscriptProvenance
import dev.mandel.layer.pods.model.TranscriptStatus
import dev.mandel.layer.pods.model.TranscriptThermalBanner
import dev.mandel.layer.pods.model.TranscriptTimelineItem
import dev.mandel.layer.pods.transcript.TranscriptSearchMatch
import dev.mandel.layer.pods.transcript.TranscriptTimeline

/** The reader's own UI state for one episode: search, quotes panel, the paragraph whose actions are open. */
@Stable
class TranscriptReaderState {
    var searchOpen by mutableStateOf(false)
    var query by mutableStateOf("")
    var matchIndex by mutableIntStateOf(0)
    var quotesOpen by mutableStateOf(false)
    var expanded by mutableStateOf<String?>(null)
    var confirmDelete by mutableStateOf(false)

    fun closeSearch() { searchOpen = false; query = ""; matchIndex = 0 }
}

/**
 * Everything the transcript items need, built once per Body recomposition. [paragraphs] and
 * [itemOfParagraph] index the same timeline as `t.items`; [active] is (paragraph, cue) under
 * the playhead; [matches] are search hits.
 */
internal class TranscriptModel(
    val a: Actions,
    val ep: Episode,
    val showTitle: String,
    val t: EpisodeTranscriptUi,
    val reader: TranscriptReaderState,
    val paragraphs: List<TranscriptParagraph>,
    val paragraphOfItem: IntArray,
    val itemOfParagraph: IntArray,
    val active: Pair<Int, Int>?,
    val matches: List<TranscriptSearchMatch>,
    val wide: Boolean,
    val current: Boolean,
    val playing: Boolean,
    /** Seek (or start) at a programme position, e.g. a tapped timestamp. */
    val onSeek: (Long) -> Unit,
    val onSaveQuote: (body: String, span: QuoteSpan) -> Unit,
    val onCopyQuote: (body: String, displayMs: Long?) -> Unit,
    val onDeleteQuote: (EpisodeQuote) -> Unit,
    /** Scroll the page so timeline item [index] (into `t.items`) is in view. */
    val onRevealItem: (Int) -> Unit,
    val onOpenLayerAi: () -> Unit,
) {
    val phase: TranscriptPhase = Fmt.transcriptPhase(t, ep.downloadState == DownloadState.DOWNLOADED)
    val seekable: Boolean = t.timed && t.timingReliable
    val matchesByParagraph: Map<Int, List<TranscriptSearchMatch>> = matches.groupBy { it.paragraphIndex }
    val currentMatch: TranscriptSearchMatch? = matches.getOrNull(reader.matchIndex.coerceIn(0, (matches.size - 1).coerceAtLeast(0)))
    val showToolbar: Boolean = t.hasContent || t.quotes.isNotEmpty()

    fun start(forceOnDevice: Boolean = t.provenance == TranscriptProvenance.ON_DEVICE, source: String? = null) {
        a.tick()
        a.c.startTranscription(ep.feedId, ep.id, preferredSourceUrl = source, forceOnDevice = forceOnDevice)
    }
}

/** Number of items [transcriptItems] always emits after the timeline (the footer). */
internal const val TRANSCRIPT_TRAILING_ITEMS = 1

/**
 * The Transcript tab, as LazyColumn items so the page (header, actions, text) scrolls as one
 * canvas: status card, the reader toolbar (or search replacing it), saved quotes, then one item
 * per paragraph or gap with stable keys, so new ranges arriving never move what's on screen.
 */
internal fun LazyListScope.transcriptItems(m: TranscriptModel) {
    item(key = "t-status", contentType = "t-status") { StatusCard(m) }
    if (m.showToolbar) item(key = "t-toolbar", contentType = "t-toolbar") {
        if (m.reader.searchOpen) SearchBar(m) else ReaderToolbar(m)
    }
    if (m.reader.quotesOpen && m.t.quotes.isNotEmpty()) {
        item(key = "t-quotes-label", contentType = "t-label") {
            Text(
                "Saved quotes", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp).semantics { heading() },
            )
        }
        itemsIndexed(m.t.quotes, key = { _, q -> "q-" + q.quoteId }, contentType = { _, _ -> "t-quote" }) { _, q -> QuoteCard(m, q) }
        item(key = "t-quotes-end", contentType = "t-divider") { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
    }
    itemsIndexed(m.t.items, key = { _, it -> it.stableKey }, contentType = { _, it -> if (it is TranscriptTimelineItem.Gap) "t-gap" else "t-para" }) { i, item ->
        when (item) {
            is TranscriptTimelineItem.Paragraph -> {
                val pIdx = m.paragraphOfItem.getOrElse(i) { -1 }
                ParagraphItem(m, item.paragraph, pIdx)
            }
            is TranscriptTimelineItem.Gap -> GapItem(m, item.gap)
        }
    }
    item(key = "t-foot", contentType = "t-foot") { Footer(m) }
}

// ---- status ----

/**
 * One card that says exactly where the transcript stands and offers the one thing to do next.
 * Measured work gets a determinate bar with real figures; unmeasurable work gets words (§8).
 * Without Layer and without a publisher file it's a single neutral line: nothing to install (§11).
 */
@Composable
private fun StatusCard(m: TranscriptModel) {
    val t = m.t
    when (m.phase) {
        TranscriptPhase.READY -> {
            if (!t.hasContent) Quiet("The transcript for this episode is empty.")
        }
        TranscriptPhase.FETCHING -> Card(
            title = "Getting the publisher's transcript…", detail = null, busy = true,
        ) { Action("Cancel") { m.a.tick(); m.a.c.cancelTranscription(m.ep.feedId, m.ep.id) } }
        TranscriptPhase.DOWNLOADING_AUDIO -> Card(
            title = "Downloading audio to transcribe",
            detail = Fmt.audioDownload(t.downloadedBytes, t.totalDownloadBytes, t.downloadProgress),
            fraction = t.downloadProgress ?: t.totalDownloadBytes.takeIf { it > 0L }?.let { (t.downloadedBytes.toFloat() / it).coerceIn(0f, 1f) },
            note = "Transcription starts as soon as it lands.",
        ) { Action("Cancel") { m.a.tick(); m.a.c.cancelTranscription(m.ep.feedId, m.ep.id) } }
        TranscriptPhase.QUEUED -> Card(
            title = Fmt.queued(t.queuedAhead), detail = coverageOrNull(t),
        ) {
            Action("Pause") { m.a.tick(); m.a.c.pauseTranscription(m.ep.feedId, m.ep.id) }
            Action("Cancel") { m.a.tick(); m.a.c.cancelTranscription(m.ep.feedId, m.ep.id) }
        }
        TranscriptPhase.RUNNING -> Card(
            title = "Transcribing on this phone",
            detail = Fmt.transcriptCoverage(t.coveredMs, t.durationMs, t.progressFraction),
            fraction = Fmt.transcriptFraction(t),
            note = when {
                t.thermal == TranscriptThermalBanner.REDUCED -> "Going slower to keep your phone cool."
                else -> "Starts where you're listening. Text appears as it's ready."
            },
        ) {
            Action("Pause") { m.a.tick(); m.a.c.pauseTranscription(m.ep.feedId, m.ep.id) }
            Action("Cancel") { m.a.tick(); m.a.c.cancelTranscription(m.ep.feedId, m.ep.id) }
        }
        TranscriptPhase.THERMAL_PAUSED -> Card(
            title = "Paused while your phone cools down",
            detail = coverageOrNull(t),
            fraction = Fmt.transcriptFraction(t),
            note = "It picks up again on its own. Everything so far is kept.",
        ) { Action("Cancel") { m.a.tick(); m.a.c.cancelTranscription(m.ep.feedId, m.ep.id) } }
        TranscriptPhase.PAUSED -> Card(
            title = "Transcription paused",
            detail = coverageOrNull(t),
            fraction = Fmt.transcriptFraction(t),
        ) {
            Action("Resume", primary = true) { m.start() }
            Action("Cancel") { m.a.tick(); m.a.c.cancelTranscription(m.ep.feedId, m.ep.id) }
        }
        TranscriptPhase.FAILED -> Card(
            title = "Transcription stopped",
            detail = Fmt.transcriptError(t.lastError),
            error = true,
        ) { Action("Retry", primary = true) { m.start() } }
        TranscriptPhase.OFFER_PUBLISHER -> Card(
            title = "Publisher transcript available",
            detail = "Read along, search and save quotes. Nothing is sent anywhere.",
        ) {
            Action("Read transcript", primary = true) { m.start(forceOnDevice = false, source = t.sources.firstOrNull()?.url) }
            if (t.layerReadiness == TranscriptLayerReadiness.READY) Action("Transcribe on device") { m.start(forceOnDevice = true) }
        }
        TranscriptPhase.OFFER_ON_DEVICE -> Card(
            title = "Transcribe on device",
            detail = "Timestamped text for reading, search and quotes. Audio stays on this phone.",
        ) { Action("Transcribe", primary = true) { m.start(forceOnDevice = true) } }
        TranscriptPhase.OFFER_DOWNLOAD -> Card(
            title = "Download & transcribe",
            detail = listOfNotNull(
                m.ep.fileSizeBytes.takeIf { it > 0L }?.let { "Downloads ${Fmt.bytes(it)} first" },
                "Audio stays on this phone",
            ).joinToString(" · "),
        ) { Action("Download & transcribe", primary = true) { m.start(forceOnDevice = true) } }
        TranscriptPhase.ACCESS_REQUIRED -> Card(
            title = "Allow on-device transcription",
            detail = "Layer can transcribe this episode on your phone once Pods is allowed to use it.",
        ) { Action("Allow access", primary = true) { m.a.tick(); m.onOpenLayerAi() } }
        TranscriptPhase.MODEL_MISSING -> Card(
            title = Fmt.modelSize(t.modelDownloadBytes),
            detail = "Download it once in Layer's AI & Models, then transcribe any episode on this phone.",
        ) { Action("Open AI & Models", primary = true) { m.a.tick(); m.onOpenLayerAi() } }
        TranscriptPhase.MODEL_DOWNLOADING -> Card(
            title = "Layer is downloading English transcription",
            detail = "Progress is in Layer's AI & Models. You can transcribe once it's ready.",
        ) { Action("Open AI & Models") { m.a.tick(); m.onOpenLayerAi() } }
        TranscriptPhase.UNSUPPORTED -> Quiet("This show doesn't publish a transcript, and this phone can't make one.")
        TranscriptPhase.UNAVAILABLE -> Quiet("This show doesn't publish a transcript for this episode.")
    }
}

private fun coverageOrNull(t: EpisodeTranscriptUi): String? =
    if (t.coveredMs > 0L || (t.durationMs ?: 0L) > 0L) Fmt.transcriptCoverage(t.coveredMs, t.durationMs, t.progressFraction) else null

@Composable
private fun Quiet(text: String) = Text(
    text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp),
)

private class CardActions { val items = mutableListOf<Triple<String, Boolean, () -> Unit>>() }

private fun CardActions.Action(label: String, primary: Boolean = false, onClick: () -> Unit) { items += Triple(label, primary, onClick) }

/**
 * Title, measured figures, a determinate bar when there's something to measure, a quiet
 * note, then the actions; they wrap onto their own row on a 360 dp cover screen.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Card(
    title: String, detail: String?, fraction: Float? = null, note: String? = null,
    busy: Boolean = false, error: Boolean = false,
    actions: CardActions.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val acts = CardActions().apply(actions).items
    Surface(
        color = scheme.surfaceContainerLow, shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(end = 8.dp)) {
                PodsIcon(
                    if (error) PodsIcons.ErrorOutline else PodsIcons.Transcript, null, Modifier.size(20.dp),
                    tint = if (error) scheme.error else scheme.primary,
                )
                Spacer(Modifier.width(10.dp))
                Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                if (busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = scheme.onSurfaceVariant)
            }
            if (!detail.isNullOrBlank()) Text(
                detail, style = MaterialTheme.typography.bodyMedium, color = if (error) scheme.onSurface else scheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 30.dp, end = 8.dp, top = 2.dp),
            )
            if (fraction != null) LinearProgressIndicator(
                progress = { fraction.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().padding(start = 30.dp, end = 8.dp, top = 10.dp).height(4.dp).clip(CircleShape),
                trackColor = scheme.surfaceContainerHighest,
            )
            if (!note.isNullOrBlank()) Text(
                note, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 30.dp, end = 8.dp, top = 8.dp),
            )
            if (acts.isNotEmpty()) FlowRow(
                Modifier.fillMaxWidth().padding(top = 4.dp, start = 22.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.Start),
            ) {
                for ((label, primary, onClick) in acts) {
                    if (primary) FilledTonalButton(onClick = onClick, modifier = Modifier.heightIn(min = 48.dp).padding(vertical = 4.dp)) { Text(label) }
                    else TextButton(onClick = onClick, modifier = Modifier.heightIn(min = 48.dp)) { Text(label) }
                }
            }
            if (acts.isEmpty()) Spacer(Modifier.height(8.dp))
        }
    }
}

// ---- toolbar & search ----

/** Provenance on the left; search, quotes and the rest on 48 dp targets. Search replaces this row while open. */
@Composable
private fun ReaderToolbar(m: TranscriptModel) {
    val t = m.t
    var menu by remember { mutableStateOf(false) }
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (t.hasContent) Fmt.transcriptProvenance(t) else "Transcript", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val sub = when {
                    !t.timed -> "No timestamps from the publisher"
                    !t.timingReliable -> "Timestamps may not match this audio"
                    else -> null
                }
                if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            if (t.hasContent) ToolButton(PodsIcons.Search, "Search transcript") { m.reader.searchOpen = true }
            if (t.quotes.isNotEmpty()) QuotesButton(t.quotes.size, m.reader.quotesOpen) { m.reader.quotesOpen = !m.reader.quotesOpen }
            if (t.hasContent) Box {
                ToolButton(PodsIcons.More, "More transcript options") { menu = true }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (t.provenance == TranscriptProvenance.PUBLISHER && t.layerReadiness == TranscriptLayerReadiness.READY &&
                        !t.status.isActive
                    ) DropdownMenuItem(
                        text = { Text("Transcribe on device instead") },
                        leadingIcon = { PodsIcon(PodsIcons.Transcript, null) },
                        onClick = { menu = false; m.start(forceOnDevice = true) },
                    )
                    DropdownMenuItem(
                        text = { Text("Delete transcript") },
                        leadingIcon = { PodsIcon(PodsIcons.Delete, null) },
                        onClick = { menu = false; m.reader.confirmDelete = true },
                    )
                }
            }
        }
    }
    if (m.reader.confirmDelete) AlertDialog(
        onDismissRequest = { m.reader.confirmDelete = false },
        title = { Text("Delete transcript?") },
        text = {
            Text(
                if (t.provenance == TranscriptProvenance.ON_DEVICE) "Saved quotes stay. Transcribing again takes a while on this phone."
                else "Saved quotes stay. You can get the publisher's transcript again any time.",
            )
        },
        confirmButton = {
            TextButton(onClick = {
                m.reader.confirmDelete = false
                m.reader.closeSearch()
                m.a.tick()
                m.a.c.deleteTranscript(m.ep.feedId, m.ep.id)
            }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = { m.reader.confirmDelete = false }) { Text("Cancel") } },
    )
}

@Composable
private fun ToolButton(@DrawableRes icon: Int, description: String, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant, onClick: () -> Unit) =
    IconButton(onClick = onClick, modifier = Modifier.size(48.dp)) { PodsIcon(icon, description, tint = tint) }

@Composable
private fun QuotesButton(count: Int, open: Boolean, onClick: () -> Unit) = Row(
    Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).clip(CircleShape)
        .clickable(role = Role.Button, onClickLabel = if (open) "Hide saved quotes" else "Show saved quotes", onClick = onClick)
        .semantics { contentDescription = "$count saved quotes"; stateDescription = if (open) "Shown" else "Hidden" }
        .padding(horizontal = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    val tint = if (open) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    PodsIcon(PodsIcons.Quote, null, Modifier.size(20.dp), tint = tint)
    Spacer(Modifier.width(4.dp))
    Text(Fmt.count(count), style = MaterialTheme.typography.labelLarge, color = tint)
}

/** In-episode search in the toolbar's place: field, "3 of 12", previous / next, close. */
@Composable
private fun SearchBar(m: TranscriptModel) {
    val r = m.reader
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val n = m.matches.size
    fun go(delta: Int) {
        if (n == 0) return
        m.a.tick()
        r.matchIndex = ((r.matchIndex + delta) % n + n) % n
        m.matches.getOrNull(r.matchIndex)?.let { m.onRevealItem(m.itemOfParagraph[it.paragraphIndex]) }
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextField(
            value = r.query,
            onValueChange = { r.query = it; r.matchIndex = 0 },
            modifier = Modifier.weight(1f).focusRequester(focus),
            placeholder = { Text("Search transcript", maxLines = 1) },
            leadingIcon = { PodsIcon(PodsIcons.Search, null) },
            suffix = if (r.query.isNotBlank()) ({
                Text(
                    if (n == 0) "No matches" else "${r.matchIndex.coerceIn(0, n - 1) + 1} of ${Fmt.count(n)}",
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }) else null,
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { go(1) }),
        )
        ToolButton(PodsIcons.ExpandLess, "Previous match") { go(-1) }
        ToolButton(PodsIcons.ExpandMore, "Next match") { go(1) }
        ToolButton(PodsIcons.Close, "Close search") { r.closeSearch() }
    }
}

// ---- paragraphs ----

/**
 * One paragraph: its timestamp (tap plays from there) and speaker, then the text. The cue under
 * the playhead is tinted, search hits are marked, nothing ever scrolls by itself (§3).
 * Long-press selects natively (Copy · Save quote); a tap opens 1-tap actions for the whole paragraph.
 * Narrow panes put the timestamp above the text; from ~480 dp it sits in a left gutter.
 */
@Composable
private fun ParagraphItem(m: TranscriptModel, p: TranscriptParagraph, pIdx: Int) {
    val scheme = MaterialTheme.colorScheme
    val activeCue = m.active?.takeIf { it.first == pIdx }?.second ?: -1
    val hits = m.matchesByParagraph[pIdx].orEmpty()
    val focus = m.currentMatch?.takeIf { it.paragraphIndex == pIdx }
    val expanded = m.reader.expanded == p.id
    val cueStyle = SpanStyle(background = scheme.primary.copy(alpha = 0.16f))
    val hitStyle = SpanStyle(background = scheme.tertiaryContainer, color = scheme.onTertiaryContainer)
    val focusStyle = SpanStyle(background = scheme.tertiary, color = scheme.onTertiary)
    val text = remember(p.text, activeCue, hits, focus, cueStyle, hitStyle, focusStyle) {
        buildAnnotatedString {
            append(p.text)
            p.cues.getOrNull(activeCue)?.let { c ->
                addStyle(cueStyle, c.startCharInParagraph.coerceIn(0, p.text.length), c.endCharInParagraph.coerceIn(0, p.text.length))
            }
            for (h in hits) {
                val s = h.startChar.coerceIn(0, p.text.length); val e = h.endChar.coerceIn(s, p.text.length)
                addStyle(if (h == focus) focusStyle else hitStyle, s, e)
            }
        }
    }
    val stamp = p.displayStartMs ?: p.rawStartMs
    val showStamp = m.t.timed && stamp != null
    val toggle = { m.reader.expanded = if (expanded) null else p.id }
    val body: @Composable () -> Unit = {
        Column {
            if (!m.wide && (showStamp || p.speaker != null)) Row(
                Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showStamp) Stamp(stamp!!, m.seekable, activeCue >= 0) { m.onSeek(stamp) }
                if (p.speaker != null) Speaker(p.speaker, Modifier.padding(start = if (showStamp) 4.dp else 0.dp))
            }
            if (m.wide && p.speaker != null) Speaker(p.speaker, Modifier.padding(top = 12.dp, bottom = 2.dp))
            SelectableParagraph(m, p, text, expanded, toggle)
            if (expanded) ParagraphActions(m, p, stamp)
        }
    }
    Box(
        Modifier.fillMaxWidth()
            .background(if (expanded) scheme.surfaceContainerLow else Color.Transparent)
            .padding(start = if (m.wide) 4.dp else 16.dp, end = 16.dp, bottom = 8.dp),
    ) {
        if (m.wide) Row(verticalAlignment = Alignment.Top) {
            Box(Modifier.width(76.dp), contentAlignment = Alignment.TopEnd) {
                if (showStamp) Stamp(stamp!!, m.seekable, activeCue >= 0) { m.onSeek(stamp) }
            }
            Spacer(Modifier.width(8.dp))
            Box(Modifier.weight(1f).padding(top = if (p.speaker == null) 12.dp else 0.dp)) { body() }
        } else body()
    }
}

@Composable
private fun Speaker(name: String, modifier: Modifier = Modifier) = Text(
    name, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = modifier,
)

/** "12:34" in a 48 dp target; plays from there. Untrustworthy timing shows the time but doesn't seek. */
@Composable
private fun Stamp(ms: Long, seekable: Boolean, active: Boolean, onSeek: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
            .then(if (seekable) Modifier.clickable(role = Role.Button, onClickLabel = "Play from ${Fmt.clock(ms)}", onClick = onSeek) else Modifier)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            Fmt.clock(ms), style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
            color = if (!seekable) scheme.onSurfaceVariant else if (active) scheme.primary else scheme.primary.copy(alpha = 0.85f),
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
        )
    }
}

/**
 * Native selection with a Pods menu: Copy (plain) and Save quote (with exact cue times).
 * "Save quote" asks the selection to copy, and the copy is caught before it reaches the
 * clipboard, so the quote is exactly what was selected.
 */
@Composable
private fun SelectableParagraph(m: TranscriptModel, p: TranscriptParagraph, text: AnnotatedString, expanded: Boolean, toggle: () -> Unit) {
    val realClipboard = LocalClipboardManager.current
    val clipboard = remember(realClipboard) { CapturingClipboard(realClipboard) }
    val toolbar = remember { QuoteToolbar() }
    CompositionLocalProvider(LocalTextToolbar provides toolbar, LocalClipboardManager provides clipboard) {
        SelectionContainer {
            Text(
                text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth().clickable(
                    onClickLabel = if (expanded) "Hide paragraph actions" else "Paragraph actions", onClick = toggle,
                    interactionSource = null, indication = null,
                ),
            )
        }
    }
    toolbar.rect?.let { rect ->
        SelectionMenu(
            rect,
            onCopy = { toolbar.copy?.invoke(); toolbar.hide(); m.a.c.recordQuoteCopy(m.ep.feedId, m.ep.id) },
            onSave = {
                clipboard.capture = { selected -> m.onSaveQuote(selected, Fmt.quoteSpan(p, selected)) }
                toolbar.copy?.invoke()
                clipboard.capture = null
                toolbar.hide()
            },
            onSelectAll = toolbar.selectAll?.let { sa -> { sa() } },
            onDismiss = { toolbar.hide() },
        )
    }
}

/** 1-tap actions for a whole paragraph, each a 48 dp target: Copy quote · Save quote · Play from here. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ParagraphActions(m: TranscriptModel, p: TranscriptParagraph, stamp: Long?) = FlowRow(
    Modifier.fillMaxWidth().padding(top = 4.dp),
    horizontalArrangement = Arrangement.spacedBy(4.dp),
) {
    PillAction(PodsIcons.Copy, "Copy quote") { m.onCopyQuote(p.text, stamp) }
    PillAction(PodsIcons.Quote, "Save quote") {
        m.onSaveQuote(p.text, QuoteSpan(p.rawStartMs, p.rawEndMs, p.displayStartMs))
        m.reader.expanded = null
    }
    if (m.seekable && stamp != null) PillAction(PodsIcons.PlayArrow, "Play from here") { m.onSeek(stamp) }
}

@Composable
private fun PillAction(@DrawableRes icon: Int, label: String, onClick: () -> Unit) = Box(
    Modifier.heightIn(min = 48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick),
    contentAlignment = Alignment.Center,
) {
    Row(
        Modifier.height(36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer).padding(start = 10.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PodsIcon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer, maxLines = 1)
    }
}

/** Between two transcribed ranges: what's missing, and (while transcription can run) "do this part next". */
@Composable
private fun GapItem(m: TranscriptModel, g: TranscriptGap) {
    val canPrioritize = m.t.provenance == TranscriptProvenance.ON_DEVICE &&
        (m.t.status.isActive || m.t.status == TranscriptStatus.PAUSED)
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .then(
                if (canPrioritize) Modifier.clickable(role = Role.Button, onClickLabel = "Transcribe this part next") {
                    m.a.tick(); m.a.c.reprioritizeTranscription(m.ep.feedId, m.ep.id, g.rawStartMs)
                    if (m.t.status == TranscriptStatus.PAUSED) m.start(forceOnDevice = true)
                } else Modifier,
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HorizontalDivider(Modifier.width(16.dp), color = scheme.outlineVariant)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(Fmt.gapLabel(g), style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
            if (canPrioritize) Text("Tap to transcribe this part next", style = MaterialTheme.typography.bodySmall, color = scheme.primary)
        }
        Spacer(Modifier.width(8.dp))
        HorizontalDivider(Modifier.width(16.dp), color = scheme.outlineVariant)
    }
}

/** After the text: the live partial line while recognition runs, then breathing room above the deck. */
@Composable
private fun Footer(m: TranscriptModel) {
    val preview = m.t.previewCues
    if (m.t.status.isActive && preview.isNotEmpty()) Text(
        preview.joinToString(" ") { it.text.trim() },
        style = MaterialTheme.typography.bodyLarge.copy(fontStyle = FontStyle.Italic),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 4, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics { contentDescription = "Transcribing: " + preview.joinToString(" ") { it.text.trim() } },
    )
    Spacer(Modifier.height(24.dp))
}

// ---- quotes ----

@Composable
private fun QuoteCard(m: TranscriptModel, q: EpisodeQuote) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        color = scheme.surfaceContainerLow, shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Column(Modifier.padding(start = 14.dp, end = 4.dp, top = 10.dp)) {
            Text(
                "“${q.body.trim()}”", style = MaterialTheme.typography.bodyLarge, maxLines = 6, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(end = 10.dp),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                val at = q.displayMs ?: q.startMs
                if (at != null && m.seekable) Stamp(at, seekable = true, active = false) { m.onSeek(at) }
                else if (at != null) Text(Fmt.clock(at), style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
                Spacer(Modifier.weight(1f))
                ToolButton(PodsIcons.Copy, "Copy quote") { m.onCopyQuote(q.body, q.displayMs) }
                ToolButton(PodsIcons.Delete, "Delete quote") { m.onDeleteQuote(q) }
            }
        }
    }
}

// ---- selection plumbing ----

/** Replaces the platform text toolbar for transcript text so the menu can offer "Save quote". */
private class QuoteToolbar : TextToolbar {
    var rect by mutableStateOf<Rect?>(null)
        private set
    var copy: (() -> Unit)? = null
        private set
    var selectAll: (() -> Unit)? = null
        private set

    override val status: TextToolbarStatus get() = if (rect != null) TextToolbarStatus.Shown else TextToolbarStatus.Hidden

    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?,
    ) {
        copy = onCopyRequested
        selectAll = onSelectAllRequested
        this.rect = rect
    }

    override fun hide() { rect = null }
}

/** Passes everything to the real clipboard, except one copy it's told to [capture]. */
private class CapturingClipboard(private val real: ClipboardManager) : ClipboardManager by real {
    var capture: ((String) -> Unit)? = null
    override fun setText(annotatedString: AnnotatedString) {
        val c = capture
        if (c != null) { capture = null; c(annotatedString.text) } else real.setText(annotatedString)
    }
}

/** The selection menu, just above the selection (or below it near the top), kept inside the window. */
@Composable
private fun SelectionMenu(rect: Rect, onCopy: () -> Unit, onSave: () -> Unit, onSelectAll: (() -> Unit)?, onDismiss: () -> Unit) {
    val gap = with(LocalDensity.current) { 12.dp.roundToPx() }
    val provider = remember(rect, gap) {
        object : PopupPositionProvider {
            override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
                val x = (rect.center.x - popupContentSize.width / 2f).toInt().coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
                val above = rect.top.toInt() - popupContentSize.height - gap
                val y = if (above > gap * 4) above else (rect.bottom.toInt() + gap).coerceAtMost(windowSize.height - popupContentSize.height)
                return IntOffset(x, y)
            }
        }
    }
    Popup(popupPositionProvider = provider, onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, shadowElevation = 6.dp, tonalElevation = 2.dp) {
            Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onCopy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Copy") }
                TextButton(onClick = onSave, modifier = Modifier.heightIn(min = 48.dp)) { Text("Save quote") }
                if (onSelectAll != null) TextButton(onClick = onSelectAll, modifier = Modifier.heightIn(min = 48.dp)) { Text("Select all") }
            }
        }
    }
}

// ---- detail tabs ----

/** What the Episode page shows under its actions. */
enum class DetailTab(val label: String) { NOTES("Notes"), CHAPTERS("Chapters"), TRANSCRIPT("Transcript") }

/**
 * Notes · Chapters · Transcript as one rounded segmented track (48 dp segments), Chapters only
 * when the episode has them. The Transcript segment carries a quiet live mark while it's being made.
 */
@Composable
internal fun DetailTabs(tabs: List<DetailTab>, selected: DetailTab, transcribing: Boolean, chapterCount: Int, onSelect: (DetailTab) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp)
            .clip(CircleShape).background(scheme.surfaceContainerHigh).padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (tab in tabs) {
            val sel = tab == selected
            Row(
                Modifier.weight(1f).heightIn(min = 48.dp).clip(CircleShape)
                    .background(if (sel) scheme.secondaryContainer else Color.Transparent)
                    .clickable(role = Role.Tab, onClickLabel = tab.label) { onSelect(tab) }
                    .semantics { stateDescription = if (sel) "Selected" else "Not selected" }
                    .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    tab.label + if (tab == DetailTab.CHAPTERS && chapterCount > 0) " · $chapterCount" else "",
                    style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (sel) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
                )
                if (tab == DetailTab.TRANSCRIPT && transcribing) {
                    Spacer(Modifier.width(6.dp))
                    Box(Modifier.size(6.dp).clip(CircleShape).background(scheme.primary).semantics { contentDescription = "Transcribing" })
                }
            }
        }
    }
}

/** "Now playing" pill: brings the playhead's paragraph into view on request; the reader never jumps on its own. */
@Composable
internal fun JumpToNowPill(modifier: Modifier = Modifier, onClick: () -> Unit) = Box(
    modifier.heightIn(min = 48.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = "Show what's playing", onClick = onClick),
    contentAlignment = Alignment.Center,
) {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, shadowElevation = 4.dp) {
        Row(Modifier.height(40.dp).padding(start = 12.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            PodsIcon(PodsIcons.Transcript, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
            Spacer(Modifier.width(8.dp))
            Text("Now playing", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onPrimaryContainer)
        }
    }
}

/** Index helpers over a timeline: paragraph number of each item, item number of each paragraph. */
internal fun timelineIndex(items: List<TranscriptTimelineItem>): Pair<IntArray, IntArray> {
    val paragraphOfItem = IntArray(items.size) { -1 }
    val itemOfParagraph = ArrayList<Int>()
    items.forEachIndexed { i, it ->
        if (it is TranscriptTimelineItem.Paragraph) { paragraphOfItem[i] = itemOfParagraph.size; itemOfParagraph += i }
    }
    return paragraphOfItem to itemOfParagraph.toIntArray()
}

/** The search runs off the main thread (§1); exposed for the page's produceState. */
internal fun searchTranscript(paragraphs: List<TranscriptParagraph>, query: String): List<TranscriptSearchMatch> =
    TranscriptTimeline.searchParagraphs(paragraphs, query)
