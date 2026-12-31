package dev.mandel.layer.pods.ui

import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.tappableElement
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarDefaults
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Surface
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.PodsController

/** Actions shared by every screen, with the small bits of UI glue (haptics, snackbars, sheets). */
class Actions(val act: MainActivity, private val clearFocus: () -> Unit, private val haptic: () -> Unit) {
    val c: PodsController get() = act.controller
    val vm: UiModel get() = act.vm

    /** The ▶/⏸ on a row or page: this episode toggles; any other starts at once (the bar shows "Connecting…" the same frame). */
    fun play(ep: Episode) {
        haptic()
        c.playOrToggleEpisode(ep.feedId, ep.id)
    }

    /** Mini-player / full player ⏸▶. */
    fun togglePlayPause() {
        haptic()
        c.togglePlayPause()
    }

    /** Search query & scroll stay intact so Search → Show/Episode → Back returns right where you were. */
    fun openShow(feedId: String) { leaveField(); vm.openShow(feedId) }
    /**
     * Rows open the episode page (search stays, so Back returns to the results). Unfolded, its show
     * takes the left half, also from the player and Downloads; For You and search results ([besideHome]) stay put.
     */
    fun openEpisode(ep: Episode) = openEpisode(ep.feedId, ep.id)
    fun openEpisode(feedId: String, episodeId: String, besideHome: Boolean = false) {
        leaveField()
        vm.overlay = null
        vm.openEpisode(feedId, episodeId, besideHome)
    }
    /** The show title on an episode page: back to the show if we came from it. */
    fun openShowFromEpisode(feedId: String, episodeId: String) { leaveField(); vm.openShowFrom(feedId, episodeId) }

    /** Unfolded, the search field you tapped from stays on screen; drop its keyboard so it doesn't cover what just opened. */
    private fun leaveField() { if (vm.split) clearFocus() }
    fun episodeSheet(ep: Episode, fromShow: Boolean, predicted: Boolean = false) { haptic(); vm.overlay = Overlay.EpisodeActions(ep, fromShow, predicted) }
    fun appSettings(focusSmartCache: Boolean = false) { vm.openOverlay(Overlay.AppSettings(focusSmartCache)) }
    fun addShow(query: String = "") { haptic(); vm.openOverlay(Overlay.AddShow(query)) }
    /** Open a page on top of the current one; closing it returns here. */
    fun pushOverlay(o: Overlay) = vm.pushOverlay(o)
    /** This one overlay went away; whatever it was opened from stays. */
    fun closeOverlay(o: Overlay) = vm.closeOverlay(o)

    /** Lossless single-episode Mark played / unplayed with snapshot Undo (C5). */
    fun markPlayed(ep: Episode, played: Boolean) {
        haptic()
        val snap = c.markPlayedWithSnapshot(ep.feedId, ep.id, played)
        if (played) {
            snack("Marked played", if (snap != null) "Undo" else null) {
                snap?.let { c.restorePlayedState(it) }
            }
        }
    }

    /** Lossless multi-episode Mark played / unplayed with batch snapshot Undo (C5). */
    fun markPlayedBatch(pairs: List<Pair<String, String>>, played: Boolean) {
        if (pairs.isEmpty()) return
        haptic()
        val snaps = c.markPlayedWithSnapshots(pairs, played)
        val label = (if (played) "Marked played" else "Marked unplayed") + if (pairs.size > 1) " (${pairs.size})" else ""
        snack(label, if (snaps.isNotEmpty()) "Undo" else null) { c.restorePlayedStates(snaps) }
    }

    /** Adds to Up Next; with nothing (or a finished episode) on the deck it goes there instead, paused. */
    fun enqueue(ep: Episode) {
        haptic()
        c.enqueueEpisode(ep.feedId, ep.id)
        val onDeck = c.playbackState.value.episode?.mediaId == ep.mediaId
        snack(if (onDeck) "Up next · ready to play" else "Added to queue")
    }

    fun removeFromQueue(ep: Episode) {
        haptic()
        c.removeFromQueue(ep.feedId, ep.id)
        snack("Removed from queue")
    }

    /** Queues downloads and says so, or that they'll wait for a connection. [count] for a batch; one episode is just "Downloading…". */
    fun download(episodes: List<Pair<String, String>>, count: Int? = null) {
        haptic()
        c.enqueueDownloads(episodes)
        snack(Fmt.downloadStarted(c.isOnline(), count))
    }

    /** Online, the ring starting again says it; offline nothing would move, so words do. */
    fun retryDownload(ep: Episode) {
        haptic()
        c.retryDownload(ep.feedId, ep.id)
        if (!c.isOnline()) snack(Fmt.downloadStarted(online = false))
    }

    /** Immediately cancels an active or queued download (C4). */
    fun cancelDownload(ep: Episode) {
        haptic()
        c.cancelDownload(ep.feedId, ep.id)
        snack("Download cancelled")
    }

    /** Deletes a downloaded episode, respecting the currently-playing guard (M10). */
    fun deleteDownload(ep: Episode) {
        haptic()
        val res = c.deleteDownloads(listOf(ep.feedId to ep.id))
        snack(Fmt.deleteDownloadMessage(res, ep.isAutoCached))
    }

    /** Promote a Smart Cache copy to a download the cache never evicts. */
    fun pin(ep: Episode) {
        haptic()
        c.pinDownload(ep.feedId, ep.id)
        snack("Kept · Smart Cache won't remove it")
    }
    fun showSettings(feedId: String) { vm.openOverlay(Overlay.ShowSettings(feedId)) }
    /** Close whatever is over the screen, however many pages deep. */
    fun dismiss() = vm.dismissOverlays()
    fun snack(text: String, action: String? = null, onAction: (() -> Unit)? = null) { vm.snack = Snack(text, action, onAction) }
    fun tick() = haptic()
}

@Composable
fun PodsRoot(act: MainActivity) {
    val vm = act.vm
    val c = act.controller
    val view = LocalView.current
    val focusManager = LocalFocusManager.current
    val a = remember(act) { Actions(act, clearFocus = { focusManager.clearFocus() }) { view.performHapticFeedback(HapticFeedbackConstants.CONFIRM) } }
    // Root only cares whether something is loaded (and errors), not every position tick.
    val pb = c.playbackState.collectAsState()
    val hasEpisode by remember { derivedStateOf { pb.value.episode != null || (pb.value.isLoading && pb.value.feed != null) } }
    val playbackError by remember { derivedStateOf { pb.value.error } }
    val downloads = c.downloadsState.collectAsState()
    val hasDownloads by remember { derivedStateOf { downloads.value.hasActivity } }
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(vm.snack) {
        val s = vm.snack ?: return@LaunchedEffect
        val r = snackbar.showSnackbar(s.text, actionLabel = s.action, duration = if (s.action != null) SnackbarDuration.Long else SnackbarDuration.Short)
        if (r == SnackbarResult.ActionPerformed) s.onAction?.invoke()
        if (vm.snack === s) vm.snack = null
    }
    LaunchedEffect(playbackError) { playbackError?.let { a.snack(it) } }

    BackHandler(enabled = vm.canGoBack) {
        val leaveSearch = vm.homeShown && !vm.selectionShown && (vm.searching || vm.searchFocused)
        // An empty but focused field only gives up its focus.
        if (!leaveSearch || vm.searching) vm.back()
        if (leaveSearch) {
            focusManager.clearFocus()
            vm.searchFocused = false
        }
    }

    // What the right half picks from while nothing is opened; ids only, so refresh ticks don't reach Root.
    val home = c.homeState.collectAsState()
    val feeds by remember { derivedStateOf { home.value.feeds.map { it.id } } }
    val recent = c.recentState.collectAsState()
    val recentScreens by remember {
        derivedStateOf {
            val (started, done) = recentSections(recent.value.episodes)
            (started + done).map { Screen.EpisodeDetail(it.episode.feedId, it.episode.id) }
        }
    }
    val predictions = c.predictionsState.collectAsState()
    val predicted by remember {
        derivedStateOf { predictions.value.predictions.map { Screen.EpisodeDetail(it.episode.feedId, it.episode.id) } }
    }
    val playingFeed by remember { derivedStateOf { pb.value.episode?.feedId } }
    val playingEpisode by remember { derivedStateOf { pb.value.episode?.let { Screen.EpisodeDetail(it.feedId, it.id) } } }

    // The gesture bar's height, minus whatever the keyboard already covers (imePadding below takes that).
    val navPad = WindowInsets.navigationBars.exclude(WindowInsets.ime).asPaddingValues().calculateBottomPadding()
    // Scroll positions (rememberLazyListState is saveable) survive going into an episode and back.
    val saved = rememberSaveableStateHolder()
    val live = remember { mutableSetOf<String>() }

    // The keyboard pushes screens and dock alike (imePadding here, once).
    // Surface (not a bare background) so text and icons get onBackground as their content colour.
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
        val split = Split.isSplit(maxWidth.value)
        val stack = vm.stack.toList()
        val panes = if (split) vm.panes(feeds, predicted, playingFeed, recentScreens, playingEpisode) else null
        val left = panes?.left
        val main = if (panes != null) panes.right else stack.last()
        SideEffect {
            vm.split = split
            if (panes != null) vm.hold(panes.right, playingFeed)
        }
        val shown = listOfNotNull(left, main)
        LaunchedEffect(stack, shown) {
            val held = if (split) vm.held else emptyList<Screen>()
            val keys = (stack + shown + held).mapTo(HashSet()) { it.toString() }
            live.filter { it !in keys }.forEach { saved.removeState(it); live -= it }
        }

        // The selection bar docks under the half being selected in; the player always stays under the main one.
        val selecting = if (vm.selecting) vm.selectionFeed?.let { Screen.Show(it) } else null
        val selectingLeft = selecting != null && left == selecting
        val selectingMain = selecting != null && main == selecting
        val bar = selectingMain || hasEpisode || hasDownloads

        PaneLayout(split) {
            // Keyed by screen in ONE list, so a show sliding from the right half to the left keeps its whole
            // composition (scroll, search). Swaps are instant cuts between opaque Surfaces: no black flashes.
            for (s in shown) key(s) {
                val onLeft = split && s == left
                val name = s.toString()
                live += name
                // Lists end just above the dock, or clear the gesture bar (scrolling behind it) when there is none.
                val docked = if (onLeft) selectingLeft else bar
                val bottom = PaddingValues(bottom = if (docked) 8.dp else navPad + 16.dp)
                Box(Modifier.layoutId(if (onLeft) Slot.LEFT else Slot.MAIN).semantics { isTraversalGroup = true }) {
                    saved.SaveableStateProvider(name) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            when (s) {
                                Screen.Home -> HomeScreen(a, bottom, detail = panes?.right)
                                Screen.Archived -> ArchivedScreen(a, bottom, detail = panes?.right)
                                is Screen.Show -> ShowScreen(
                                    a, s.feedId, bottom, showBack = !split || onLeft,
                                    openEpisode = (panes?.right as? Screen.EpisodeDetail)?.takeIf { it.feedId == s.feedId }?.episodeId,
                                )
                                is Screen.EpisodeDetail -> EpisodeScreen(a, s.feedId, s.episodeId, bottom, beside = left)
                            }
                        }
                    }
                }
            }
            if (main == null) PaneState(
                "No shows yet", "Episodes of the show you pick will be here.", Modifier.layoutId(Slot.MAIN).fillMaxSize(),
            )
            Box(Modifier.layoutId(Slot.SNACKBAR)) { SnackbarHost(snackbar) { PodsSnackbar(it) } }
            if (selectingLeft) Box(Modifier.layoutId(Slot.LEFT_BAR)) { BottomDock(a, selecting.feedId, hasEpisode = false, hasDownloads = false) }
            // The player and selection bars are there on the next frame after a tap; a strip on its own slides in and out.
            Box(Modifier.layoutId(Slot.DOCK)) {
                AnimatedVisibility(
                    visible = bar,
                    enter = if (selectingMain || hasEpisode) EnterTransition.None else expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    BottomDock(a, selecting?.feedId.takeIf { selectingMain }, hasEpisode, hasDownloads)
                }
            }
        }
    } }

    when (val o = vm.overlay) {
        null -> {}
        Overlay.Player -> PlayerSheet(a)
        Overlay.SleepTimer -> SleepTimerOverlay(a)
        Overlay.SpeedPicker -> SpeedOverlay(a)
        Overlay.Downloads -> DownloadsSheet(a)
        is Overlay.EpisodeActions -> EpisodeSheet(a, o.episode, o.fromShow, o.predicted)
        // One branch for every settings page: the sheets below stay up while the top one changes.
        is Overlay.SettingsPage -> SettingsSheets(a)
        is Overlay.AddShow -> AddShowSheet(a, o)
        is Overlay.ConfirmDownload -> ConfirmDownloadDialog(a, o)
        Overlay.TasteProfile -> TasteProfileSheet(a)
    }
}

/** The places in a [PaneLayout]. Folded, only [MAIN], [DOCK] and [SNACKBAR] are used. */
private enum class Slot { LEFT, MAIN, LEFT_BAR, DOCK, SNACKBAR }

/** Material's snackbar without its built-in 12 dp outer margin; [PaneLayout] places it cleanly. */
@Composable
private fun PodsSnackbar(data: SnackbarData) {
    val label = data.visuals.actionLabel
    Snackbar(
        shape = TileShape,
        action = label?.let {
            {
                TextButton(
                    onClick = { data.performAction() },
                    colors = ButtonDefaults.textButtonColors(contentColor = SnackbarDefaults.actionColor),
                ) { Text(it) }
            }
        },
    ) { Text(data.visuals.message) }
}

/**
 * The window: one screen over its dock, or two equal halves with a 1 dp hinge
 * line between them. Docks are measured first and screens get what's left
 * above, so a dock pushes content up and never covers a last row. One layout
 * for both, so folding or moving a screen across never rebuilds it.
 */
@Composable
private fun PaneLayout(split: Boolean, content: @Composable () -> Unit) {
    val hinge = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    val tappable = WindowInsets.tappableElement
    val ime = WindowInsets.ime
    Layout(
        content = content,
        modifier = Modifier.fillMaxSize().drawWithContent {
            drawContent()
            if (split) {
                val line = 1.dp.roundToPx()
                drawRect(hinge, Offset(((size.width.toInt() - line) / 2).toFloat(), 0f), Size(line.toFloat(), size.height))
            }
        },
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val line = if (split) 1.dp.roundToPx() else 0
        val leftWidth = if (split) (width - line) / 2 else 0
        val mainWidth = width - line - leftWidth
        val mainX = leftWidth + line
        fun find(slot: Slot): Measurable? = measurables.firstOrNull { it.layoutId == slot }
        fun docked(w: Int) = Constraints(minWidth = w, maxWidth = w, maxHeight = height)

        val leftBar = find(Slot.LEFT_BAR)?.measure(docked(leftWidth))
        val dock = find(Slot.DOCK)?.measure(docked(mainWidth))
        val leftHeight = height - (leftBar?.height ?: 0)
        val mainHeight = height - (dock?.height ?: 0)
        val left = find(Slot.LEFT)?.measure(Constraints.fixed(leftWidth, leftHeight))
        val main = find(Slot.MAIN)?.measure(Constraints.fixed(mainWidth, mainHeight))
        val snackBottom = SnackbarSpot.bottom(
            dock = dock?.height ?: 0,
            tappable = tappable.getBottom(this),
            ime = ime.getBottom(this),
            edge = SnackbarSpot.EDGE_DP.dp.roundToPx(),
            gap = SnackbarSpot.GAP_DP.dp.roundToPx(),
        )
        val snackWidth = SnackbarSpot.maxWidth(
            pane = mainWidth,
            gutter = SnackbarSpot.GUTTER_DP.dp.roundToPx(),
            cap = SnackbarSpot.MAX_WIDTH_DP.dp.roundToPx(),
        )
        val snackbar = find(Slot.SNACKBAR)?.measure(
            Constraints(maxWidth = snackWidth, maxHeight = (height - snackBottom).coerceAtLeast(0)),
        )
        layout(width, height) {
            left?.placeRelative(0, 0)
            leftBar?.placeRelative(0, leftHeight)
            main?.placeRelative(mainX, 0)
            dock?.placeRelative(mainX, mainHeight)
            snackbar?.placeRelative(mainX + (mainWidth - snackbar.width) / 2, height - snackBottom - snackbar.height)
        }
    }
}

/**
 * Everything docked under a screen, with the navigation bar inset applied
 * here and nowhere else: the selection bar alone while selecting in
 * [selectingFeed], otherwise the download strip (while there's something to
 * show) over the player deck.
 */
@Composable
private fun BottomDock(a: Actions, selectingFeed: String?, hasEpisode: Boolean, hasDownloads: Boolean) {
    val selectingHere = selectingFeed != null
    // The surface also fills the gesture area, so it matches whichever bar is at the very bottom.
    val color = if (selectingHere || hasEpisode) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surfaceContainerHigh
    Surface(Modifier.fillMaxWidth(), color = color) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            AnimatedVisibility(
                visible = hasDownloads && !selectingHere,
                enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut(),
            ) {
                // No divider: the deck's own hairline and the tone step already separate the two.
                DownloadStatusStrip(a)
            }
            if (selectingFeed != null) SelectionBar(a, selectingFeed)
            else if (hasEpisode) PlaybackBar(a)
        }
    }
}

/** The player deck with its own subscription, so playback ticks recompose the deck alone. */
@Composable
private fun PlaybackBar(a: Actions) {
    val p by a.c.playbackState.collectAsState()
    MiniPlayer(a, p)
}
