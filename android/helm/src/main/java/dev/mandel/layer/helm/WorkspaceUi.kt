package dev.mandel.layer.helm

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.design.TwoPaneMin

internal fun PaneRect.modifier() = Modifier.absoluteOffset(x.dp, y.dp).size(width.dp, height.dp).clipToBounds()

@Composable
internal fun BoxWithConstraintsScope.workspaceLayout(
    posture: Posture?, homeOnLeft: Boolean, fraction: Float?,
): PaneLayout {
    val density = LocalDensity.current
    val inset = WindowInsets.statusBars.getTop(density) / density.density
    return resolvePaneLayout(maxWidth.value, maxHeight.value, TwoPaneMin.value,
        homeOnLeft, fraction, posture, density.density, inset)
}

@Composable
internal fun WorkspaceDivider(layout: PaneLayout, resizable: Boolean, resize: (Float?) -> Unit) {
    val line = layout.divider ?: return
    val colors = MaterialTheme.colorScheme
    if (line.width > 0f) Box(line.modifier().background(colors.outlineVariant))
    if (layout.fixed || !resizable) return
    val side = layout.secondary
    val collapsed = side == null
    val room = (layout.primary.width + (side?.width ?: 0f) - (if (collapsed) 1f else 0f)).coerceAtLeast(1f)
    val onLeft = collapsed || layout.primary.x > side.x
    val pane = if (onLeft) "Home" else "detail"
    val density = LocalDensity.current.density
    val latestCollapsed by rememberUpdatedState(collapsed)
    val latestRoom by rememberUpdatedState(room)
    var drag by remember(onLeft) { mutableStateOf<Float?>(null) }
    val state = rememberDraggableState { delta ->
        val r = latestRoom
        val change = if (onLeft) delta else -delta
        val base = drag ?: ((side?.width ?: 0f) / r)
        val raw = base + change / (r * density)
        val next = if (onLeft) homeFraction(raw, r) else detailFraction(raw, r)
        drag = next
        resize(next)
    }
    val handleX = if (collapsed) 0f else (line.x - 23.5f).coerceAtLeast(0f)
    val handleWidth = if (collapsed) 28.dp else TouchMin
    Box(
        Modifier.absoluteOffset(handleX.dp, (line.height / 2 - 36).dp).size(handleWidth, 72.dp)
            .draggable(state, Orientation.Horizontal, onDragStopped = {
                val current = drag
                drag = null
                if (onLeft && current != null) resize(snapHomeFraction(current, latestRoom))
            })
            .pointerInput(onLeft) {
                detectTapGestures(
                    onTap = { if (latestCollapsed) resize(null) },
                    onDoubleTap = { resize(null) },
                )
            }
            .semantics {
                contentDescription = if (collapsed) "Show $pane" else "Resize $pane"
                customActions = buildList {
                    add(CustomAccessibilityAction("Reset panes") { resize(null); true })
                    add(CustomAccessibilityAction("Widen $pane") { resize(.65f); true })
                    add(CustomAccessibilityAction("Narrow $pane") { resize(.35f); true })
                    if (onLeft) add(CustomAccessibilityAction(if (collapsed) "Show Home" else "Hide Home") {
                        resize(if (collapsed) null else 0f); true
                    })
                }
            },
        contentAlignment = if (collapsed) Alignment.CenterStart else Alignment.Center,
    ) {
        Box(
            Modifier
                .padding(start = if (collapsed) 3.dp else 0.dp)
                .size(if (collapsed) 4.dp else 5.dp, if (collapsed) 44.dp else 36.dp)
                .background(if (drag == null) colors.outline else colors.primary, CircleShape)
        )
    }
}

internal data class PaneChrome(val collapse: () -> Unit, val active: Boolean, val hasUp: Boolean)
internal val LocalPaneChrome = compositionLocalOf<PaneChrome?> { null }

internal class OwnerNavigation(initial: Nav, private val changed: (Nav) -> Unit) {
    var nav by mutableStateOf(initial)
        private set
    val prefills = mutableMapOf<String, Pair<String, String>>()
    var dirty = false
    var focusThread: String? = null
    var pending by mutableStateOf<(() -> Unit)?>(null)
        private set

    fun dispatch(next: Nav, commit: () -> Unit = {}) {
        val leaving = nav.open?.active != next.open?.active
        guard(leaving) {
            if ((next.open?.active?.detail as? ChatDetail.SideThread)?.threadId != focusThread) focusThread = null
            nav = next
            prefills.keys.retainAll(next.destinations.filterIsInstance<ActiveDest.NewSkill>().map { it.draftId }.toSet())
            changed(next)
            commit()
        }
    }

    fun guard(leaving: Boolean = true, action: () -> Unit) {
        Phone.openedByOwner.value = null
        if (leaving && dirty) {
            pending = action
        } else {
            pending = null
            action()
        }
    }

    fun confirm(discard: Boolean) {
        val action = pending ?: return
        pending = null
        if (discard) {
            dirty = false
            action()
        }
    }
}

internal val LocalNavigation = staticCompositionLocalOf<OwnerNavigation> { error("Missing owner navigation") }

@Composable
internal fun trackEditor(dirty: Boolean): OwnerNavigation {
    val navigation = LocalNavigation.current
    SideEffect { navigation.dirty = dirty }
    DisposableEffect(navigation) { onDispose { navigation.dirty = false } }
    return navigation
}

@Composable
internal fun WorkspacePanes(
    nav: Nav, layout: PaneLayout, slots: SaveableStateHolder, raised: Boolean,
    onFocus: (Boolean) -> Unit, close: () -> Unit, content: @Composable (Pane, PaneRect) -> Unit,
) {
    val panes = nav.project(layout.split)
    val active = nav.open?.active
    val detail = active?.detail
    for (pane in listOfNotNull(panes.primary, panes.secondary)) {
        val primary = pane == panes.primary
        if (!primary && raised) continue
        key(pane) {
            val rect = if (primary && !raised) layout.primary else requireNotNull(layout.secondary)
            val bottom = (layout.primary.y + layout.primary.height - rect.y - rect.height).coerceAtLeast(0f)
            val modifier = rect.modifier().consumeWindowInsets(PaddingValues(bottom = bottom.dp))
                .then(if (primary) Modifier.onFocusChanged { onFocus(it.hasFocus) }.focusGroup() else Modifier)
            val chrome = if (layout.split && detail != null)
                PaneChrome(close, pane == Pane.Active, detail.up != null) else null
            val stateKey = when (pane) {
                Pane.Home -> "home"
                Pane.Dashboard -> "dashboard"
                Pane.Active -> requireNotNull(active).entityKey
                Pane.Detail -> requireNotNull(detail).entityKey(requireNotNull(active))
            }
            Box(modifier) {
                CompositionLocalProvider(LocalPaneChrome provides chrome) {
                    slots.SaveableStateProvider(stateKey) {
                        content(pane, rect)
                    }
                }
            }
        }
    }
}
