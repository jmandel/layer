package dev.mandel.layer.pods.ui

import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Surface
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.PodsController

/** Actions shared by every screen, with the small bits of UI glue (haptics, snackbars, sheets). */
class Actions(val act: MainActivity, private val haptic: () -> Unit) {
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
    fun openShow(feedId: String) { vm.open(Screen.Show(feedId)) }
    /** Rows open the episode page (search stays, so Back returns to the results). */
    fun openEpisode(ep: Episode) = openEpisode(ep.feedId, ep.id)
    fun openEpisode(feedId: String, episodeId: String) { vm.overlay = null; vm.open(Screen.EpisodeDetail(feedId, episodeId)) }
    /** The show title on an episode page: back to the show if we came from it. */
    fun openShowFromEpisode(feedId: String) { vm.openShowFrom(feedId) }
    fun episodeSheet(ep: Episode, fromShow: Boolean, predicted: Boolean = false) { haptic(); vm.overlay = Overlay.EpisodeActions(ep, fromShow, predicted) }
    fun appSettings(focusSmartCache: Boolean = false) { vm.overlay = Overlay.AppSettings(focusSmartCache) }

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
    fun showSettings(feedId: String) { vm.overlay = Overlay.ShowSettings(feedId) }
    fun dismiss() { vm.overlay = null }
    fun snack(text: String, action: String? = null, onAction: (() -> Unit)? = null) { vm.snack = Snack(text, action, onAction) }
    fun tick() = haptic()
}

@Composable
fun PodsRoot(act: MainActivity) {
    val vm = act.vm
    val c = act.controller
    val view = LocalView.current
    val focusManager = LocalFocusManager.current
    val a = remember(act) { Actions(act) { view.performHapticFeedback(HapticFeedbackConstants.CONFIRM) } }
    // Root only cares whether something is loaded (and errors), not every position tick.
    val pb = c.playbackState.collectAsState()
    val hasEpisode by remember { derivedStateOf { pb.value.episode != null } }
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

    BackHandler(enabled = vm.selecting || vm.stack.size > 1 || vm.searching || vm.searchFocused || vm.tab != HomeTab.FEEDS) {
        if (vm.top == Screen.Home && vm.searchFocused && !vm.searching) {
            focusManager.clearFocus()
            vm.searchFocused = false
        } else if (vm.top == Screen.Home && vm.searching) {
            vm.back()
            focusManager.clearFocus()
            vm.searchFocused = false
        } else {
            vm.back()
        }
    }

    val selectingHere = vm.selecting && (vm.top as? Screen.Show)?.feedId == vm.selectionFeed
    val bar = selectingHere || hasEpisode || hasDownloads
    // The gesture bar's height, minus whatever the keyboard already covers (imePadding below takes that).
    val navPad = WindowInsets.navigationBars.exclude(WindowInsets.ime).asPaddingValues().calculateBottomPadding()
    // Lists end just above the bottom dock, or clear the gesture bar (scrolling behind it) when there is none.
    val listBottom: Dp = if (bar) 8.dp else navPad + 16.dp
    // Scroll positions (rememberLazyListState is saveable) survive going into an episode and back.
    val saved = rememberSaveableStateHolder()
    val stack = vm.stack.toList()
    val live = remember { mutableSetOf<String>() }
    LaunchedEffect(stack) {
        val keys = stack.mapTo(HashSet()) { it.toString() }
        live.filter { it !in keys }.forEach { saved.removeState(it); live -= it }
    }

    // One column: the screen takes what's left above ONE bottom dock, so the dock pushes every
    // screen up instead of covering its last row. The keyboard pushes both (imePadding here, once).
    // Surface (not a bare background) so text and icons get onBackground as their content colour.
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { Column(Modifier.fillMaxSize().imePadding()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            // Instant zero-dip transition + opaque per-screen Surface: zero black flashes on push or Back.
            AnimatedContent(
                targetState = stack,
                contentKey = { it.last() },
                transitionSpec = { EnterTransition.None togetherWith ExitTransition.None },
                label = "screen",
            ) { st ->
                val s = st.last()
                val key = s.toString()
                live += key
                saved.SaveableStateProvider(key) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        val bottom = PaddingValues(bottom = listBottom)
                        when (s) {
                            Screen.Home -> HomeScreen(a, bottom)
                            is Screen.Show -> ShowScreen(a, s.feedId, bottom)
                            is Screen.EpisodeDetail -> EpisodeScreen(a, s.feedId, s.episodeId, bottom)
                            Screen.Archived -> ArchivedScreen(a, bottom)
                        }
                    }
                }
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = if (bar) 0.dp else navPad))
        }
        // The player and selection bars are there on the next frame after a tap; a strip on its own slides in and out.
        AnimatedVisibility(
            visible = bar,
            enter = if (selectingHere || hasEpisode) EnterTransition.None else expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            BottomDock(a, selectingHere, hasEpisode, hasDownloads)
        }
    } }

    when (val o = vm.overlay) {
        null -> {}
        Overlay.Player -> PlayerSheet(a)
        Overlay.SleepTimer -> SleepTimerOverlay(a)
        Overlay.Downloads -> DownloadsSheet(a)
        is Overlay.EpisodeActions -> EpisodeSheet(a, o.episode, o.fromShow, o.predicted)
        is Overlay.ShowSettings -> ShowSettingsSheet(a, o.feedId)
        is Overlay.AppSettings -> AppSettingsSheet(a, o.focusSmartCache)
        Overlay.AddByUrl -> AddByUrlDialog(a)
        is Overlay.ConfirmDownload -> ConfirmDownloadDialog(a, o)
    }
}

/**
 * Everything docked under the screen, with the navigation bar inset applied
 * here and nowhere else: the selection bar alone while selecting, otherwise
 * the download strip (while there's something to show) over the player deck.
 */
@Composable
private fun BottomDock(a: Actions, selectingHere: Boolean, hasEpisode: Boolean, hasDownloads: Boolean) {
    // The surface also fills the gesture area, so it matches whichever bar is at the very bottom.
    val color = if (selectingHere || hasEpisode) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surfaceContainerHigh
    Surface(Modifier.fillMaxWidth(), color = color) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            AnimatedVisibility(
                visible = hasDownloads && !selectingHere,
                enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut(),
            ) {
                Column(Modifier.fillMaxWidth()) {
                    DownloadStatusStrip(a)
                    if (hasEpisode) HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
            if (selectingHere) (a.vm.top as? Screen.Show)?.let { SelectionBar(a, it.feedId) }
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
