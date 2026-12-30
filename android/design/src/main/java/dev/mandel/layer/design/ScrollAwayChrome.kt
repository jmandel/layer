package dev.mandel.layer.design

import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

/** One per scrolling pane. Call [show] to reveal the header immediately, e.g. on a tab switch. */
@Stable
class ScrollAwayState {
    internal var offsetPx by mutableFloatStateOf(0f)
        private set
    internal var heightPx = 0f
        private set
    private var settling: Job? = null
    /** Which way it was last clearly going: below 0 away, above 0 back, and 0 once it has come to rest. */
    private var direction = 0f
    internal var pinned = false
        set(value) {
            field = value
            if (value) show()
        }

    fun show() {
        settling?.cancel()
        offsetPx = 0f
        direction = 0f
    }

    internal fun resize(height: Int) {
        settling?.cancel()
        val fraction = if (heightPx > 0f) offsetPx / heightPx else 0f
        heightPx = height.toFloat()
        offsetPx = fraction * heightPx
    }

    // Observe only the distance the body actually moved, including flings. Take nothing
    // from the child or its parents. Overscroll and programmatic jumps have no delta.
    internal val connection = object : NestedScrollConnection {
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            if (!pinned && consumed.y != 0f && heightPx > 0f) {
                settling?.cancel()
                // Less than a pixel may only be a finger resting.
                if (abs(consumed.y) >= 1f) direction = sign(consumed.y)
                offsetPx = (offsetPx + consumed.y).coerceIn(-heightPx, 0f)
            }
            return Offset.Zero
        }
    }

    /** It finishes what it was doing from about a third of the way. */
    internal fun target(nearTop: Boolean): Float {
        val cut = if (direction < 0f) 0.35f else if (direction > 0f) 0.65f else 0.5f
        return if (pinned || nearTop || heightPx == 0f || -offsetPx < heightPx * cut) 0f else -heightPx
    }

    internal fun settle(scope: CoroutineScope, nearTop: Boolean) {
        settling?.cancel()
        val end = target(nearTop)
        if (offsetPx == end) {
            direction = 0f
            return
        }
        settling = scope.launch {
            // Compose's frame clock applies the system motion duration scale, including zero.
            animate(offsetPx, end, animationSpec = tween(LayerMotion.Standard)) { value, _ -> offsetPx = value }
            direction = 0f
        }
    }
}

// Hiding while the first item still starts below the pane edge would leave a blank strip.
// The first item can be shorter than the header and already inside the before-content padding.
private fun ScrollableState.nearTop(height: Float): Boolean = when (this) {
    is LazyListState -> layoutInfo.visibleItemsInfo.firstOrNull()?.let { it.index == 0 && -it.offset < height } == true
    is LazyGridState -> layoutInfo.visibleItemsInfo.firstOrNull()?.let { it.index == 0 && -it.offset.y < height } == true
    is ScrollState -> value < height
    else -> !canScrollBackward
}

@Composable
private fun touchExplorationEnabled(): Boolean {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(AccessibilityManager::class.java) }
    var enabled by remember(manager) { mutableStateOf(manager?.isTouchExplorationEnabled == true) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled = it }
        manager?.addTouchExplorationStateChangeListener(listener)
        onDispose { manager?.removeTouchExplorationStateChangeListener(listener) }
    }
    return enabled
}

/**
 * Fills a bounded pane below its status bar. Pass the body's vertical [scrollState] and
 * use the supplied top inset as scrollable content padding. Keep composers outside.
 * Set [pinned] while search is focused or non-empty. Touch exploration pins automatically.
 */
@Composable
fun ScrollAwayScaffold(
    scrollState: ScrollableState,
    modifier: Modifier = Modifier,
    pinned: Boolean = false,
    state: ScrollAwayState = remember { ScrollAwayState() },
    header: @Composable () -> Unit,
    content: @Composable (top: Dp) -> Unit,
) {
    val pin = touchExplorationEnabled() || pinned
    SideEffect { state.pinned = pin }
    LaunchedEffect(state, scrollState, pin) {
        if (pin) return@LaunchedEffect
        snapshotFlow { scrollState.canScrollBackward to scrollState.isScrollInProgress }.collect { (away, moving) ->
            // Also covers scrollToItem(0), a list shrinking to fit and a newly unfolded pane.
            if (!away) state.show()
            else if (!moving) state.settle(this, scrollState.nearTop(state.heightPx))
        }
    }

    // Measure header and body in one pass so even the very first frame has the right inset.
    // Only the graphics layer observes the offset. Scrolling never changes the inset.
    SubcomposeLayout(modifier.clipToBounds().nestedScroll(state.connection)) { constraints ->
        val bar = subcompose(Slot.Header) {
            Surface(
                Modifier.fillMaxWidth().onSizeChanged { state.resize(it.height) }
                    .graphicsLayer { translationY = state.offsetPx },
                content = header,
            )
        }.single().measure(constraints.copy(minHeight = 0))
        val top = bar.height.toDp()
        val body = subcompose(Slot.Body) { content(top) }.map { it.measure(constraints) }
        layout(constraints.maxWidth, constraints.maxHeight) {
            body.forEach { it.placeRelative(0, 0) }
            bar.placeRelative(0, 0)
        }
    }
}

private enum class Slot { Header, Body }
