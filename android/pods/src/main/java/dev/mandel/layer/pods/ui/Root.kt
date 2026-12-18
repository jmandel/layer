package dev.mandel.layer.pods.ui

import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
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
import androidx.compose.foundation.layout.padding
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

    fun openShow(feedId: String) { vm.clearSearch(); vm.open(Screen.Show(feedId)) }
    /** Rows open the episode page (search stays, so Back returns to the results). */
    fun openEpisode(ep: Episode) = openEpisode(ep.feedId, ep.id)
    fun openEpisode(feedId: String, episodeId: String) { vm.overlay = null; vm.open(Screen.EpisodeDetail(feedId, episodeId)) }
    /** The show title on an episode page: back to the show if we came from it. */
    fun openShowFromEpisode(feedId: String) { vm.clearSearch(); vm.openShowFrom(feedId) }
    fun episodeSheet(ep: Episode, fromShow: Boolean, predicted: Boolean = false) { haptic(); vm.overlay = Overlay.EpisodeActions(ep, fromShow, predicted) }
    fun appSettings() { vm.overlay = Overlay.AppSettings }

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
    val a = remember(act) { Actions(act) { view.performHapticFeedback(HapticFeedbackConstants.CONFIRM) } }
    // Root only cares whether something is loaded (and errors), not every position tick.
    val pb = c.playbackState.collectAsState()
    val hasEpisode by remember { derivedStateOf { pb.value.episode != null } }
    val playbackError by remember { derivedStateOf { pb.value.error } }
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(vm.snack) {
        val s = vm.snack ?: return@LaunchedEffect
        val r = snackbar.showSnackbar(s.text, actionLabel = s.action, duration = if (s.action != null) SnackbarDuration.Long else SnackbarDuration.Short)
        if (r == SnackbarResult.ActionPerformed) s.onAction?.invoke()
        if (vm.snack === s) vm.snack = null
    }
    LaunchedEffect(playbackError) { playbackError?.let { a.snack(it) } }

    BackHandler(enabled = vm.selecting || vm.stack.size > 1 || vm.searching || vm.tab != HomeTab.FEEDS) { vm.back() }

    val selectingHere = vm.selecting && (vm.top as? Screen.Show)?.feedId == vm.selectionFeed
    val bar = selectingHere || hasEpisode
    // The gesture bar's height, minus whatever the keyboard already covers (imePadding below takes that).
    val navPad = WindowInsets.navigationBars.exclude(WindowInsets.ime).asPaddingValues().calculateBottomPadding()
    // Lists end just above the bottom bar, or clear the gesture bar (scrolling behind it) when there is none.
    val listBottom: Dp = if (bar) 8.dp else navPad + 16.dp
    // Scroll positions (rememberLazyListState is saveable) survive going into an episode and back.
    val saved = rememberSaveableStateHolder()
    val stack = vm.stack.toList()
    val live = remember { mutableSetOf<String>() }
    LaunchedEffect(stack) {
        val keys = stack.mapTo(HashSet()) { it.toString() }
        live.filter { it !in keys }.forEach { saved.removeState(it); live -= it }
    }

    // One column: the screen takes what's left above ONE bottom bar, so the bar pushes every
    // screen up instead of covering its last row. The keyboard pushes both (imePadding here, once).
    // Surface (not a bare background) so text and icons get onBackground as their content colour.
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { Column(Modifier.fillMaxSize().imePadding()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            AnimatedContent(
                targetState = stack,
                contentKey = { it.last() },
                transitionSpec = {
                    val forward = targetState.size > initialState.size
                    (slideInHorizontally(tween(220)) { w -> if (forward) w / 5 else -w / 5 } + fadeIn(tween(220)))
                        .togetherWith(slideOutHorizontally(tween(180)) { w -> if (forward) -w / 8 else w / 8 } + fadeOut(tween(150)))
                },
                label = "screen",
            ) { st ->
                val s = st.last()
                val key = s.toString()
                live += key
                saved.SaveableStateProvider(key) {
                    val bottom = PaddingValues(bottom = listBottom)
                    when (s) {
                        Screen.Home -> HomeScreen(a, bottom)
                        is Screen.Show -> ShowScreen(a, s.feedId, bottom)
                        is Screen.EpisodeDetail -> EpisodeScreen(a, s.feedId, s.episodeId, bottom)
                        Screen.Archived -> ArchivedScreen(a, bottom)
                    }
                }
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = if (bar) 0.dp else navPad))
        }
        when {
            selectingHere -> (vm.top as? Screen.Show)?.let { SelectionBar(a, it.feedId) }
            hasEpisode -> PlaybackBar(a)
        }
    } }

    when (val o = vm.overlay) {
        null -> {}
        Overlay.Player -> PlayerSheet(a)
        is Overlay.EpisodeActions -> EpisodeSheet(a, o.episode, o.fromShow, o.predicted)
        is Overlay.ShowSettings -> ShowSettingsSheet(a, o.feedId)
        Overlay.AppSettings -> AppSettingsSheet(a)
        Overlay.AddByUrl -> AddByUrlDialog(a)
        is Overlay.ConfirmDownload -> ConfirmDownloadDialog(a, o)
    }
}

/** The mini-player with its own subscription, so playback ticks recompose the bar alone. */
@Composable
private fun PlaybackBar(a: Actions) {
    val p by a.c.playbackState.collectAsState()
    MiniPlayer(a, p)
}
