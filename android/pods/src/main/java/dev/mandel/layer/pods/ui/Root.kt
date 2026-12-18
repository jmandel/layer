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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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

    fun play(ep: Episode) {
        haptic()
        val cur = c.playbackState.value.episode
        if (cur?.id == ep.id && cur.feedId == ep.feedId) c.togglePlayPause() else c.playEpisode(ep.feedId, ep.id)
    }

    fun openShow(feedId: String) { vm.clearSearch(); vm.open(Screen.Show(feedId)) }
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
    val playback by c.playbackState.collectAsState()
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(vm.snack) {
        val s = vm.snack ?: return@LaunchedEffect
        val r = snackbar.showSnackbar(s.text, actionLabel = s.action, duration = if (s.action != null) SnackbarDuration.Long else SnackbarDuration.Short)
        if (r == SnackbarResult.ActionPerformed) s.onAction?.invoke()
        if (vm.snack === s) vm.snack = null
    }
    LaunchedEffect(playback.error) { playback.error?.let { a.snack(it) } }

    BackHandler(enabled = vm.selecting || vm.stack.size > 1 || vm.searching || vm.tab != HomeTab.FEEDS) { vm.back() }

    val selectingHere = vm.selecting && (vm.top as? Screen.Show)?.feedId == vm.selectionFeed
    val bar = selectingHere || playback.episode != null
    val navPad = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    // Lists end above the bottom bar, or clear the gesture bar when there is none.
    val listBottom: Dp = if (bar) 8.dp else navPad + 16.dp

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        contentWindowInsets = WindowInsets(0),
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            when {
                selectingHere -> (vm.top as? Screen.Show)?.let { SelectionBar(a, it.feedId) }
                playback.episode != null -> MiniPlayer(a, playback)
            }
        },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            AnimatedContent(
                targetState = vm.top,
                transitionSpec = {
                    val forward = targetState !is Screen.Home
                    (slideInHorizontally(tween(220)) { w -> if (forward) w / 5 else -w / 5 } + fadeIn(tween(220)))
                        .togetherWith(slideOutHorizontally(tween(180)) { w -> if (forward) -w / 8 else w / 8 } + fadeOut(tween(150)))
                },
                label = "screen",
            ) { s ->
                val bottom = PaddingValues(bottom = listBottom)
                when (s) {
                    Screen.Home -> HomeScreen(a, bottom)
                    is Screen.Show -> ShowScreen(a, s.feedId, bottom)
                    Screen.Archived -> ArchivedScreen(a, bottom)
                }
            }
        }
    }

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
