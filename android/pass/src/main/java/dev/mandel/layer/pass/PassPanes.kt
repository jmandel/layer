package dev.mandel.layer.pass

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerTopBar
import dev.mandel.layer.design.TwoPaneMin
import dev.mandel.layer.design.screenGutter
import dev.mandel.layer.pass.MainActivity.Screen
import dev.mandel.layer.vault.DevicesScreen

@Composable
internal fun Panes(act: PassHost) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        PaneContent(act, maxWidth)
    }
}

// Observe the route inside the subcomposition that renders it. Capturing a route
// outside BoxWithConstraints left the previous pane visible at unchanged bounds.
@Composable
private fun PaneContent(act: PassHost, maxWidth: Dp) {
    var query by rememberSaveable { mutableStateOf("") }
    val browse = rememberLazyListState()
    val search = key(query.trim()) { rememberLazyListState() }
    var leaving by remember(act.memory.generation) { mutableStateOf<Screen?>(null) }
    val screen = act.screen
    val detailId = when (screen) {
        is Screen.View -> screen.id
        is Screen.Edit -> screen.id
        else -> null
    }
    val detailScroll = key(detailId) { rememberScrollState() }
    val memory = act.memory
    fun navigate(to: Screen) {
        memory.draft = null
        act.screen = to
    }
    val go: (Screen) -> Unit = { to ->
        if (!memory.saving && screen != to) {
            if (memory.draft?.dirty == true) leaving = to else navigate(to)
        }
    }
    val back = { go((screen as? Screen.Edit)?.id?.let { Screen.View(it) } ?: Screen.List) }
    BackHandler(screen != Screen.List, onBack = back)
    val split = maxWidth >= TwoPaneMin && screen != Screen.Devices
    val gutter = if (split) 16.dp else screenGutter(maxWidth)
    Row(Modifier.fillMaxSize()) {
        if (split || screen == Screen.List) {
            ListPane(act, query, { query = it }, browse, search, go, gutter, split, Modifier.weight(1f))
        }
        if (split) VerticalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
        if (split || screen != Screen.List) {
            val scheme = MaterialTheme.colorScheme
            Surface(Modifier.weight(1f).fillMaxHeight(), color = if (split) scheme.surfaceContainerLow else scheme.surface) {
                val entry = act.snapshot?.entries?.firstOrNull { it.id == detailId }
                key(screen) {
                    when {
                        screen == Screen.Devices -> DevicesScreen(act.access, back, act::revoke)
                        screen == Screen.List -> Notice(LayerIcons.Key, "Select an entry", "Its details appear here.",
                            Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()))
                        detailId != null && entry == null -> Notice(
                            LayerIcons.Key, "Entry unavailable", "It may have been deleted on another device.",
                            Modifier.fillMaxSize(), "Back" to back,
                        )
                        screen is Screen.View && entry != null -> ViewScreen(act, entry, go, gutter, split, detailScroll)
                        screen is Screen.Edit -> EditScreen(act, entry, back, gutter, split)
                    }
                }
            }
        }
    }
    leaving?.takeIf { memory.draft?.dirty == true }?.let { to ->
        AlertDialog(
            onDismissRequest = { leaving = null },
            title = { Text("Discard changes?") },
            text = { Text("This entry has changes that aren't saved.") },
            confirmButton = { DangerButton("Discard") { leaving = null; navigate(to) } },
            dismissButton = { DialogButton("Keep editing") { leaving = null } },
        )
    }
}

@Composable
internal fun PaneHeader(
    title: String, gutter: Dp, split: Boolean, back: () -> Unit,
    subtitle: String? = null, close: Boolean = false, actions: (@Composable () -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(color = if (split) scheme.surfaceContainerLow else scheme.surface) {
        LayerTopBar(
            title, gutter, subtitle,
            leadingIcon = if (close) LayerIcons.Close else LayerIcons.Back,
            leadingDescription = if (close) "Close entry" else "Back",
            onLeadingClick = back, trailing = actions,
        )
    }
}
