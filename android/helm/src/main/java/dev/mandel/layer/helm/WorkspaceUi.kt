package dev.mandel.layer.helm

import android.view.HapticFeedbackConstants
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toOffset
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerMotion
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.design.TwoPaneMin
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun BoxWithConstraintsScope.workspaceLayout(
    posture: Posture?, homeOnLeft: Boolean, fraction: Float?,
): PaneLayout {
    val density = LocalDensity.current
    val inset = WindowInsets.statusBars.getTop(density) / density.density
    return resolvePaneLayout(maxWidth.value, maxHeight.value, TwoPaneMin.value,
        homeOnLeft, fraction, posture, density.density, inset)
}

/**
 * A divider while it's held and until it settles. Only then does [commit] hear of a width, as a share of the [room],
 * so nothing kept or read by the rest of the app changes on the way. Travel is the lane's width in pixels.
 *
 * Home hidden is a width of 0. A detail pushed out has no width to keep, so it's closed instead: [close] is false if
 * it's still there afterwards, and [asks] tells whether the owner would be asked first. Then it comes back.
 */
@Stable
internal class DividerDrag(
    val home: Boolean, private val room: Float, private val density: Float, private val crease: Float?,
    private val close: () -> Boolean = { false }, private val asks: () -> Boolean = { false },
    private val commit: (Float?) -> Unit,
) {
    private val travel = DragTravel()
    private val narrowest = homeMinFraction(room) * room
    private val within = 0f..(1 - homeMinFraction(room)) * room * density
    private var finger = 0f
    private var hiding = false
    private var decided: Float? = null
    var held by mutableStateOf(false)
        private set
    /** Under the finger, or still on its way to where it was let go for. */
    var active by mutableStateOf(false)
        private set
    val lane get() = travel.at / density
    /** The lane is under its readable width, and partly out of sight. Read in composition, it only counts when that changes. */
    val under by derivedStateOf { active && lane < narrowest }

    /** Where the panes of [layout] are now. Home comes in along [strip], if there is one, as a detail goes out. */
    fun arrange(layout: PaneLayout, panes: Projection, density: Float, strip: PaneStrip?): PaneArrangement =
        if (strip != null && under) strip.at(lane / narrowest, density) else layout.dragged(lane).arrange(panes, density)

    /** Takes the divider from [rest], its settled width in dp, or from wherever it's still moving. */
    fun grab(rest: Float) {
        if (active) travel.stop() else travel.move(rest * density)
        finger = travel.at
        decided = null
        hiding = hides()
        held = true
        active = true
    }

    /** True when letting go now would hide the lane and wouldn't have before, or the other way round. */
    fun move(dx: Float): Boolean {
        finger += if (home) dx else -dx
        travel.move(finger.coerceIn(within))
        val was = hiding
        hiding = hides()
        return hiding != was
    }

    private fun hides() = snapHomeFraction(lane / room, room) == 0f

    private fun closes(to: Float) = !home && to == 0f

    fun release(scope: CoroutineScope, velocityX: Float) {
        val velocity = if (home) velocityX else -velocityX
        val to = settleDivider(lane, velocity / density, room, crease)
        held = false
        // With an unsaved edit it's back in place behind the question, and staying needs no more moving.
        if (closes(to) && asks() && !close()) settle(scope, homeMinFraction(room), velocity)
        else settle(scope, to, velocity)
    }

    private fun settle(scope: CoroutineScope, to: Float, velocity: Float) {
        decided = to
        travel.settle(scope, to * room * density, velocity, within) {
            if (!closes(to)) finish()
            else {
                decided = null
                // An edit made since it was let go has it ask after all.
                if (close()) cancel() else settle(scope, homeMinFraction(room), 0f)
            }
        }
    }

    /** Ends it here. What was already let go for still counts, except that a change of window never asks anything. */
    fun finish() {
        val to = decided
        cancel()
        when {
            to == null -> Unit
            !closes(to) -> commit(to)
            !asks() -> close()
        }
    }

    /** Puts it back where it was. */
    fun cancel() {
        travel.stop()
        decided = null
        held = false
        active = false
    }
}

/**
 * Takes the panes to where [navigation] is, along [strip] or at once without one. Returns the navigation at the strip's
 * other end while both are in view: the one being left, or the one a Back swipe would go to.
 */
@Composable
internal fun PaneMotion.other(navigation: OwnerNavigation, strip: PaneStrip?, close: () -> Unit): Nav? {
    val nav = navigation.nav
    val leaving = leaving(nav).takeIf { strip != null }
    val scope = rememberCoroutineScope()
    LaunchedEffect(nav, leaving != null) { follow(nav, leaving) }
    // Closing a detail beside its owner can be watched under the finger. Nothing is closed until it's let go.
    PredictiveBackHandler(strip != null && leaving == null && nav.backClosesDetail && !navigation.dirty) { events ->
        try {
            peeking = true
            events.collect { peek(it.progress) }
            if (navigation.nav == nav) close()
            // An edit made meanwhile has it ask first.
            if (navigation.nav == nav) restore()
        } catch (e: CancellationException) {
            scope.launch { restore() }
            throw e
        }
    }
    return leaving ?: if (peeking && strip != null && nav.backClosesDetail) nav.closeDetail() else null
}

/**
 * [close] and [commit] stay those of the pane the drag was made for: one let go of may end only after the panes have
 * changed. A drag of a detail is for that detail alone, and closes nothing once the owner is somewhere else.
 */
@Composable
internal fun rememberDividerDrag(
    layout: PaneLayout, home: Boolean, navigation: OwnerNavigation, close: () -> Unit, commit: (Float?) -> Unit,
): DividerDrag {
    val density = LocalDensity.current.density
    val open = navigation.nav.open.takeUnless { home }
    val drag = remember(home, open, layout.room, layout.crease, layout.fixed, density) {
        fun there() = open != null && navigation.nav.open == open
        DividerDrag(home, layout.room.coerceAtLeast(1f), density, layout.crease,
            close = { there() && run { close(); !there() } }, asks = { navigation.dirty }, commit = commit)
    }
    DisposableEffect(drag) { onDispose { drag.finish() } }
    return drag
}

/** This close to the line a touch is the divider's. In the rest of its target, only a sideways drag nobody else wants is. */
private val GRIP = 8.dp
private val HANDLE_HEIGHT = 72.dp

/** On the parent of the panes, so what's beside the divider can still be tapped, held and scrolled. */
@Composable
private fun Modifier.dividerGestures(drag: DividerDrag, layout: PaneLayout, arrange: () -> PaneArrangement, reset: () -> Unit): Modifier {
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val rest by rememberUpdatedState(layout.secondary?.width ?: 0f)
    val now by rememberUpdatedState(arrange)
    val latestReset by rememberUpdatedState(reset)
    // Taken away for a slide or a Back swipe, this can't finish settling, and [drag] may outlive it.
    DisposableEffect(drag) { onDispose { drag.finish() } }
    return pointerInput(drag) {
        var tappedAt: Long? = null
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val line = now().handle(drag.home) ?: return@awaitEachGesture
            val across = abs(down.position.x - line.center.x)
            if (across > TouchMin.toPx() / 2 || abs(down.position.y - line.center.y) > HANDLE_HEIGHT.toPx() / 2) return@awaitEachGesture
            val gripped = across <= GRIP.toPx()
            if (gripped) down.consume()
            val slop = viewConfiguration.touchSlop
            val speed = VelocityTracker().apply { addPointerInputChange(down) }
            var x: Float
            while (true) {
                // Beside the grip the panes' own gestures see each move first.
                val event = awaitPointerEvent(if (gripped) PointerEventPass.Initial else PointerEventPass.Main)
                val change = event.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                // The press itself, which a button there has taken. Only a taken move is somebody else's drag.
                if (!change.previousPressed) continue
                if (event.changes.size > 1 || !gripped && change.isConsumed) return@awaitEachGesture
                if (gripped) change.consume()
                if (!change.pressed) {
                    if (!gripped) return@awaitEachGesture
                    val again = tappedAt?.let { change.uptimeMillis - it <= viewConfiguration.doubleTapTimeoutMillis } == true
                    tappedAt = if (again) null else change.uptimeMillis
                    if (again) latestReset()
                    return@awaitEachGesture
                }
                speed.addPointerInputChange(change)
                val moved = change.position - down.position
                if (abs(moved.x) > slop && abs(moved.x) > abs(moved.y)) {
                    change.consume()
                    x = down.position.x + if (moved.x > 0) slop else -slop
                    drag.grab(rest)
                    if (drag.move(change.position.x - x)) view.performHapticFeedback(HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE)
                    x = change.position.x
                    break
                }
                if (!gripped && abs(moved.y) > slop) return@awaitEachGesture
            }
            tappedAt = null
            var released = false
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    event.changes.forEach { it.consume() }
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    speed.addPointerInputChange(change)
                    if (drag.move(change.position.x - x)) view.performHapticFeedback(HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE)
                    x = change.position.x
                    if (!change.pressed) {
                        released = true
                        drag.release(scope, speed.calculateVelocity().x)
                        break
                    }
                }
            } finally {
                if (!released) drag.cancel()
            }
        }
    }
}

/** What's seen of the divider, and all TalkBack needs of it. Touches go past it to [dividerGestures]. */
@Composable
private fun DividerHandle(drag: DividerDrag, settle: (Float?) -> Unit, close: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pane = if (drag.home) "Home" else "detail"
    Box(
        Modifier.layoutId(HANDLE).semantics {
            contentDescription = "Resize $pane"
            customActions = buildList {
                add(CustomAccessibilityAction("Reset panes") { settle(null); true })
                add(CustomAccessibilityAction("Widen $pane") { settle(.65f); true })
                add(CustomAccessibilityAction("Narrow $pane") { settle(.35f); true })
                if (drag.home) add(CustomAccessibilityAction("Hide Home") { settle(0f); true })
                else add(CustomAccessibilityAction("Close detail") { close(); true })
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(4.dp, 36.dp).background(if (drag.held) colors.primary else colors.outline, CircleShape))
    }
}

private const val HANDLE = "divider"

/**
 * Moves the panes from one navigation to the next. [progress] is where the [PaneStrip] is. What's leaving is kept,
 * with the navigation it was drawn from, until it's out of sight.
 */
@Stable
internal class PaneMotion(nav: Nav) {
    private var last by mutableStateOf(nav)
    private var from by mutableStateOf<Nav?>(null)
    val progress = Animatable(nav.stripEnd)
    /** Back is being swiped, and Home is seen coming without anything having been closed. */
    var peeking by mutableStateOf(false)

    /** Known in the same composition [nav] first is, before [follow] has heard of it. */
    fun leaving(nav: Nav): Nav? = when {
        nav == last -> from
        last.slidesTo(nav) -> last
        else -> from?.takeIf { it.slidesTo(nav) }
    }

    suspend fun follow(nav: Nav, leaving: Nav?) {
        last = nav
        from = leaving
        peeking = false
        if (leaving == null) progress.snapTo(nav.stripEnd)
        else {
            progress.animateTo(nav.stripEnd, SLIDE)
            from = null
        }
    }

    suspend fun peek(closed: Float) {
        if (peeking) progress.snapTo(1f - closed)
    }

    suspend fun restore() {
        if (!peeking) return
        progress.animateTo(1f, SLIDE)
        peeking = false
    }

    /** Without the slide, for a pane whose state is being thrown away. */
    fun skipTo(nav: Nav) {
        last = nav
        from = null
        peeking = false
    }

    private companion object {
        val SLIDE = tween<Float>(LayerMotion.Spatial, easing = LayerMotion.Easing)
        val Nav.stripEnd get() = if (open?.active?.detail != null) 1f else 0f
    }
}

internal data class PaneChrome(val collapse: () -> Unit, val active: Boolean, val hasUp: Boolean)
internal val LocalPaneChrome = compositionLocalOf<PaneChrome?> { null }

/** Hides or shows Home beside what's open. [attention] is for what waits in it while it's hidden. */
internal data class HomeToggle(val shown: Boolean, val attention: Boolean, val toggle: () -> Unit) {
    val description get() = when {
        shown -> "Hide Home"
        attention -> "Show Home. Another chat needs you"
        else -> "Show Home"
    }
}
internal val LocalHomeToggle = compositionLocalOf<HomeToggle?> { null }

@Composable
internal fun HomeToggleButton(home: HomeToggle) = Box {
    LayerIconButton(LayerIcons.Sidebar, home.description, home.toggle, tint = MaterialTheme.colorScheme.onSurface)
    if (home.attention) AttentionDot(Modifier.align(Alignment.TopEnd).padding(top = 9.dp, end = 9.dp))
}

/** How far a pane's content has been scrolled by hand, for a bar that isn't told by the list itself. */
internal class PaneScroll : NestedScrollConnection {
    private var above by mutableFloatStateOf(0f)
    val scrolled get() = above > 0f
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        above = (above - consumed.y).coerceAtLeast(0f)
        return Offset.Zero
    }
}
internal val LocalPaneScroll = compositionLocalOf<PaneScroll?> { null }

internal class OwnerNavigation(initial: Nav, private val changed: (Nav) -> Unit) {
    var nav by mutableStateOf(initial)
        private set
    val prefills = mutableMapOf<String, Pair<String, String>>()
    var dirty by mutableStateOf(false)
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

/** Whether the pane is where the owner is, and not only seen on its way in or out. */
internal val LocalPaneLive = compositionLocalOf { true }

@Composable
internal fun trackEditor(dirty: Boolean): OwnerNavigation {
    val navigation = LocalNavigation.current
    val live = LocalPaneLive.current
    SideEffect { if (live) navigation.dirty = dirty }
    DisposableEffect(navigation, live) { onDispose { if (live) navigation.dirty = false } }
    return navigation
}

/** Where a pane on its way out registers for Back, and never hears of it. */
@Composable
private fun rememberDeafBack(): OnBackPressedDispatcherOwner {
    val owner = LocalLifecycleOwner.current
    return remember(owner) {
        object : OnBackPressedDispatcherOwner {
            override val lifecycle = owner.lifecycle
            override val onBackPressedDispatcher = OnBackPressedDispatcher()
        }
    }
}

/**
 * Every pane has one place in one layout, whatever moves, so none is ever composed twice or loses what it holds.
 * [arrange] is read only while measuring and drawing. [drag] is null where the divider can't be moved.
 */
@Composable
internal fun WorkspacePanes(
    slots: List<PaneSlot>, layout: PaneLayout, states: SaveableStateHolder, arrange: () -> PaneArrangement,
    drag: DividerDrag?, settle: (Float?) -> Unit,
    onFocus: (Boolean) -> Unit, close: () -> Unit, content: @Composable (PaneSlot) -> Unit,
) {
    val back = checkNotNull(LocalOnBackPressedDispatcherOwner.current)
    val deaf = rememberDeafBack()
    val colors = MaterialTheme.colorScheme
    Layout(
        modifier = Modifier.fillMaxSize().clipToBounds()
            .drawBehind {
                for (line in arrange().lines) drawRect(colors.outlineVariant, line.topLeft.toOffset(), line.size.toSize())
            }
            .then(if (drag == null) Modifier else Modifier.dividerGestures(drag, layout, arrange) { settle(null) }),
        content = {
            for (slot in slots) key(slot.pane) {
                val pane = slot.pane
                val active = slot.nav.open?.active
                val detail = active?.detail
                val bottom = (layout.primary.y + layout.primary.height - slot.rect.y - slot.rect.height).coerceAtLeast(0f)
                val chrome = if (layout.split && detail != null)
                    PaneChrome(close, pane == Pane.Active, detail.up != null) else null
                val stateKey = when (pane) {
                    Pane.Home -> "home"
                    Pane.Dashboard -> "dashboard"
                    Pane.Active -> requireNotNull(active).entityKey
                    Pane.Detail -> requireNotNull(detail).entityKey(requireNotNull(active))
                }
                val scroll = remember(stateKey) { PaneScroll() }
                // Beside something, Home is the quieter surface. Whatever it draws on "surface" follows.
                val rail = remember(colors) { colors.copy(surface = colors.surfaceContainerLow, background = colors.surfaceContainerLow) }
                val scheme = if (pane == Pane.Home && layout.split) rail else colors
                Box(
                    Modifier.layoutId(pane).touchedOnlyWhile(slot.live).clipToBounds().consumeWindowInsets(PaddingValues(bottom = bottom.dp))
                        .then(if (slot.primary) Modifier.onFocusChanged { onFocus(it.hasFocus) }.focusGroup() else Modifier)
                        .then(if (slot.live) Modifier else Modifier.seenOnly())
                        .background(scheme.surface).nestedScroll(scroll),
                ) {
                    MaterialTheme(colorScheme = scheme) {
                        CompositionLocalProvider(
                            LocalPaneChrome provides chrome, LocalPaneScroll provides scroll, LocalPaneLive provides slot.live,
                            LocalOnBackPressedDispatcherOwner provides if (slot.live) back else deaf,
                        ) {
                            states.SaveableStateProvider(stateKey) { content(slot) }
                        }
                    }
                }
            }
            if (drag != null) DividerHandle(drag, settle, close)
        },
    ) { measurables, constraints ->
        val now = arrange()
        val placed = measurables.mapNotNull { child ->
            val id = child.layoutId
            val rect = if (id == HANDLE) now.handle(drag?.home != false)?.let { line ->
                val size = IntSize(TouchMin.roundToPx(), HANDLE_HEIGHT.roundToPx())
                IntRect(IntOffset((line.center.x - size.width / 2).coerceAtLeast(0), line.center.y - size.height / 2), size)
            } else now.panes[id]
            rect?.let { child.measure(Constraints.fixed(it.width.coerceAtLeast(0), it.height.coerceAtLeast(0))) to it.topLeft }
        }
        layout(constraints.maxWidth, constraints.maxHeight) { placed.forEach { (child, at) -> child.place(at) } }
    }
}

/**
 * Takes every touch before the content sees it, unless [live]. Always there, because a finger already down only
 * reaches what was there when it came down.
 */
@Composable
private fun Modifier.touchedOnlyWhile(live: Boolean): Modifier {
    val now by rememberUpdatedState(live)
    return pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (!now) event.changes.forEach { it.consume() }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
private fun Modifier.seenOnly() = clearAndSetSemantics {}
    .focusProperties { canFocus = false; enter = { FocusRequester.Cancel } }.focusGroup()
