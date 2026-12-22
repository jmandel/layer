package dev.mandel.layer.pods.ui

import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp

/**
 * How far the content under a [ScrollAwayLayout] starts below its top edge (the header's
 * full height). Pull-to-refresh reads it so its circle comes out from under the header,
 * not from behind it.
 */
val LocalScrollAwayTop = compositionLocalOf { 0.dp }

/**
 * Content-first scrolling chrome (UX Manifesto §13): the header moves off screen exactly
 * as far as the content actually scrolled (1:1, `consumed` not `available`, so a short list
 * that can't move never strands its header half-way), comes straight back on the way up,
 * and settles fully open or fully closed when the finger lifts.
 *
 * Never hides while [pinned] (search focused or holding a query, TalkBack touch
 * exploration on), and always reopens when the list is back at its very top, so the top
 * padding under the header is never left showing as a blank band.
 */
@Stable
class ScrollAwayChrome {
    /** Collapsible height: the header without its [ScrollAwayLayout] edge. Written by the layout. */
    var heightPx: Float = 0f
        internal set(value) {
            field = value
            if (offsetPx < -value) offsetPx = -value
        }

    /** 0 = fully shown, -[heightPx] = fully hidden. Read only in graphicsLayer, so a scroll never recomposes the header. */
    var offsetPx by mutableFloatStateOf(0f)
        private set

    var pinned by mutableStateOf(false)
        internal set

    /** Whether the list under the chrome is at (or within a header's height of) its top. */
    internal var nearTop: () -> Boolean = { false }
    internal var atTop: () -> Boolean = { false }

    val connection = object : NestedScrollConnection {
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            if (pinned || heightPx <= 0f) {
                if (offsetPx != 0f) offsetPx = 0f
                return Offset.Zero
            }
            val next = if (consumed.y > 0f && atTop()) 0f else offsetPx + consumed.y
            offsetPx = next.coerceIn(-heightPx, 0f)
            return Offset.Zero
        }

        override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
            settle()
            return Velocity.Zero
        }
    }

    /** Snap to fully open or fully closed (open whenever hiding would leave the top padding showing). */
    suspend fun settle() {
        if (pinned || heightPx <= 0f) { offsetPx = 0f; return }
        val target = if (nearTop() || offsetPx > -heightPx / 2f) 0f else -heightPx
        if (offsetPx != target) animate(offsetPx, target, animationSpec = tween(160)) { v, _ -> offsetPx = v }
    }

    /** Bring the header back (tab switch, a programmatic scroll, a newly pinned search). */
    suspend fun reveal(animated: Boolean = true) {
        if (offsetPx == 0f) return
        if (animated) animate(offsetPx, 0f, animationSpec = tween(160)) { v, _ -> offsetPx = v } else offsetPx = 0f
    }
}

/** True while TalkBack's touch exploration is on; live, so turning it on mid-screen pins the chrome at once. */
@Composable
fun rememberTouchExploration(): Boolean {
    val ctx = LocalContext.current
    val am = remember(ctx) { ctx.getSystemService(AccessibilityManager::class.java) }
    var enabled by remember(am) { mutableStateOf(am?.isTouchExplorationEnabled == true) }
    DisposableEffect(am) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled = it }
        am?.addTouchExplorationStateChangeListener(listener)
        onDispose { am?.removeTouchExplorationStateChangeListener(listener) }
    }
    return enabled
}

/**
 * A [ScrollAwayChrome] for one screen. [pinned]: the user is typing or holding a query.
 * [resetKey]: when it changes (a new tab, a new list) the header comes back.
 * [list] says where the list under the chrome is; null means "unknown, treat as top".
 */
@Composable
fun rememberScrollAwayChrome(pinned: Boolean, resetKey: Any? = null, list: ScrollPosition? = null): ScrollAwayChrome {
    val chrome = remember { ScrollAwayChrome() }
    val talkBack = rememberTouchExploration()
    val pin = pinned || talkBack
    val position by rememberUpdatedState(list)
    SideEffect {
        chrome.pinned = pin
        chrome.atTop = { position?.atTop() ?: true }
        chrome.nearTop = { position?.within(chrome.heightPx) ?: true }
    }
    LaunchedEffect(pin) { if (pin) chrome.reveal() }
    LaunchedEffect(resetKey) { chrome.reveal(animated = false) }
    return chrome
}

/** Where a lazy list or grid is, without recomposing anything as it scrolls. */
fun interface ScrollPosition {
    /** (firstVisibleItemIndex, firstVisibleItemScrollOffset). */
    fun first(): Pair<Int, Int>
    fun atTop(): Boolean = first().let { it.first == 0 && it.second == 0 }
    fun within(px: Float): Boolean = first().let { it.first == 0 && it.second < px }
}

fun LazyListState.scrollPosition() = ScrollPosition { firstVisibleItemIndex to firstVisibleItemScrollOffset }
fun LazyGridState.scrollPosition() = ScrollPosition { firstVisibleItemIndex to firstVisibleItemScrollOffset }

/**
 * Lays [header] over [content] and hands [content] the header's measured height as its top
 * inset (frame-exact, no one-frame jump: the header is measured first, in the same pass).
 * The header slides with [ScrollAwayChrome.offsetPx] through a graphics layer only.
 *
 * [edge] (the 2 dp refresh hairline) rides under the header and sticks to the top of the
 * pane once the header has gone, so activity stays visible (One Indicator Per Fact, §8).
 * The header paints an opaque background, so content scrolling under it never shows through.
 */
@Composable
fun ScrollAwayLayout(
    chrome: ScrollAwayChrome,
    modifier: Modifier = Modifier,
    header: @Composable () -> Unit,
    edge: (@Composable () -> Unit)? = null,
    content: @Composable (top: Dp) -> Unit,
) {
    val bg = MaterialTheme.colorScheme.background
    SubcomposeLayout(modifier.clipToBounds().nestedScroll(chrome.connection)) { constraints ->
        val loose = constraints.copy(minWidth = constraints.maxWidth, minHeight = 0)
        val head = subcompose(ChromeSlot.HEADER) { Box(Modifier.fillMaxWidth().background(bg)) { header() } }.map { it.measure(loose) }
        val headH = head.maxOfOrNull { it.height } ?: 0
        val line = edge?.let { e -> subcompose(ChromeSlot.EDGE) { e() }.map { it.measure(loose) } }.orEmpty()
        val lineH = line.maxOfOrNull { it.height } ?: 0
        chrome.heightPx = headH.toFloat()
        val top = (headH + lineH).toDp()
        val body = subcompose(ChromeSlot.CONTENT) {
            CompositionLocalProvider(LocalScrollAwayTop provides top) { content(top) }
        }.map { it.measure(constraints) }
        layout(constraints.maxWidth, constraints.maxHeight) {
            body.forEach { it.placeRelative(0, 0) }
            line.forEach { it.placeRelativeWithLayer(0, headH) { translationY = chrome.offsetPx } }
            head.forEach { it.placeRelativeWithLayer(0, 0) { translationY = chrome.offsetPx } }
        }
    }
}

private enum class ChromeSlot { HEADER, EDGE, CONTENT }
