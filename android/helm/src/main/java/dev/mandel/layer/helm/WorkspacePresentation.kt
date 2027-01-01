package dev.mandel.layer.helm

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import dev.mandel.layer.design.LayerMotion
import kotlin.math.abs
import kotlin.math.roundToInt

/** Bounds in window pixels, retained even for a zero-thickness crease. */
internal data class Posture(
    val left: Int, val top: Int, val right: Int, val bottom: Int,
    val horizontal: Boolean, val halfOpen: Boolean, val separating: Boolean, val occluding: Boolean,
)

internal enum class Pane { Home, Dashboard, Active, Detail }

internal data class Projection(val primary: Pane, val secondary: Pane? = null)

internal fun Nav.project(split: Boolean): Projection = when {
    open == null -> Projection(Pane.Home, Pane.Dashboard.takeIf { split })
    open.active.detail == null -> Projection(Pane.Active, Pane.Home.takeIf { split })
    split -> Projection(Pane.Active, Pane.Detail)
    else -> Projection(Pane.Detail)
}

/** Whether only the detail beside the same destination comes or goes. Anything else changes places at once. */
internal fun Nav.slidesTo(next: Nav): Boolean {
    val from = open?.active ?: return false
    val to = next.open?.active ?: return false
    return from.entityKey == to.entityKey && (from.detail == null) != (to.detail == null)
}

/** Whether Back would close the detail, rather than go up inside it or leave what's open. */
internal val Nav.backClosesDetail get() = open?.active?.detail?.let { it.up == null } == true && !backLeaves

/** A pane to draw, and the navigation it's drawn from. One that isn't [live] is only seen, on its way in or out. */
internal data class PaneSlot(val pane: Pane, val nav: Nav, val rect: PaneRect, val primary: Boolean, val live: Boolean = true)

/** What [nav] shows in [layout], and from [other], while they slide, the pane beside the active one that [nav] doesn't have. */
internal fun paneSlots(nav: Nav, layout: PaneLayout, raised: Boolean = false, other: Nav? = null, otherLayout: PaneLayout? = null): List<PaneSlot> {
    val shown = nav.project(layout.split)
    val extra = other?.project(true)?.secondary?.takeIf { it != shown.secondary }
    return listOfNotNull(
        PaneSlot(shown.primary, nav, if (raised) requireNotNull(layout.secondary) else layout.primary, primary = true),
        shown.secondary?.takeUnless { raised }?.let { PaneSlot(it, nav, requireNotNull(layout.secondary), primary = false) },
        if (extra == null) null else otherLayout?.secondary?.let { PaneSlot(extra, other, it, primary = false, live = false) },
    ).sortedBy { it.pane }
}

internal fun detailFraction(value: Float, room: Float): Float {
    val min = maxOf(.35f, 240f / room).coerceAtMost(.5f)
    return value.coerceIn(min, 1f - min)
}

internal fun homeMinFraction(room: Float): Float =
    maxOf(.35f, 240f / room).coerceAtMost(.5f)

/** Home's settled share: 0 when it's hidden, else one that can be read in this [room]. What was asked for is kept for a wider one. */
internal fun homeFraction(value: Float, room: Float): Float {
    if (value <= 0f) return 0f
    val min = homeMinFraction(room)
    return value.coerceIn(min, 1f - min)
}

/** On release, snap into collapsed (0) if dragged past halfway under the readable minimum, else back to minimum. */
internal fun snapHomeFraction(value: Float, room: Float): Float {
    val min = homeMinFraction(room)
    val clamped = value.coerceIn(0f, 1f - min)
    return when {
        clamped < min * .55f -> 0f
        clamped < min -> min
        else -> clamped
    }
}

/** How near a flat crease a released divider goes to it, in dp. */
private const val CREASE_PULL = 12f

/**
 * The share a divider let go at [lane] settles on, or 0 to hide the lane. [velocity] is in dp per second, positive
 * when it widens the lane. Once it's under its readable width, the lane can be thrown shut or back open.
 */
internal fun settleDivider(lane: Float, velocity: Float, room: Float, crease: Float? = null): Float {
    val at = lane / room
    if (at <= homeMinFraction(room)) return when {
        velocity <= -LayerMotion.Fling.value -> 0f
        velocity >= LayerMotion.Fling.value -> homeMinFraction(room)
        else -> snapHomeFraction(at, room)
    }
    val fold = crease?.div(room)?.takeIf { detailFraction(it, room) == it }
    if (fold != null && abs(lane - crease) <= CREASE_PULL) return fold
    return detailFraction(at, room)
}

/** Home beside something else leaves that the wider part. */
internal const val HOME_RAIL = .38f

/** Home's share beside an open destination, null for the default, and the one it had before it was hidden. */
internal data class HomeRail(val fraction: Float? = null, val reopen: Float? = null) : java.io.Serializable {
    /** For [resolvePaneLayout]. Beside the Deck, Home has its half. */
    fun beside(active: Boolean): Float? = if (active) fraction ?: HOME_RAIL else null
    fun toggled() = if (fraction == 0f) HomeRail(reopen, reopen) else HomeRail(0f, fraction)
    fun settled(at: Float?) = if (at == 0f) copy(fraction = 0f) else HomeRail(at, at)
}

/** Whether a chat other than [open] waits for the owner or has failed. */
internal fun othersNeedOwner(heads: List<Head>, states: Map<String, ChatLiveState>, open: String?): Boolean =
    heads.any { it.id != open && (it.asks || states[it.id]?.let { s -> s.needsYou || s.failed } == true) }

internal data class PaneRect(val x: Float, val y: Float, val width: Float, val height: Float)
internal fun PaneRect.screenEdges(screenWidth: Float): Pair<Boolean, Boolean> =
    if (screenWidth <= 0f) false to false else (x <= 1f) to (x + width >= screenWidth - 1f)

internal data class PaneLayout(
    val primary: PaneRect,
    val secondary: PaneRect? = null,
    val divider: PaneRect? = null,
    val tabletop: Boolean = false,
    val fixed: Boolean = false,
    /** How wide the secondary is with the divider on a flat crease. */
    val crease: Float? = null,
) {
    val split get() = secondary != null
    val room get() = primary.width + (secondary?.width ?: 0f)

    /** Let the lower editor temporarily use the upper display if the IME covers its half. */
    fun raiseEditor(imeHeight: Float, primaryFocused: Boolean) =
        tabletop && primaryFocused && primary.height - imeHeight < 160f
}

/**
 * Rectangles in dp relative to the status-bar inset content. Secondary is the resizable lane:
 * Home on the left, Detail or Dashboard on the right, or either above a tabletop crease.
 * A null fraction means balanced on the actual crease, which can be off center.
 * A separating fold is a physical constraint. A flat crease is just a snap target.
 */
internal fun resolvePaneLayout(
    width: Float, height: Float, minWidth: Float, homeOnLeft: Boolean, fraction: Float? = null,
    fold: Posture? = null, density: Float = 1f, topInset: Float = 0f,
): PaneLayout {
    val h = (height - topInset).coerceAtLeast(0f)
    val full = PaneRect(0f, 0f, width, h)
    val feature = fold?.takeIf {
        when {
            it.left > it.right || it.top > it.bottom -> false
            it.horizontal -> it.left <= 0 && it.right / density >= width - 1 &&
                it.top / density > topInset && it.bottom / density < height
            else -> it.top / density <= topInset && it.bottom / density >= height - 1 &&
                it.left > 0 && it.right / density < width
        }
    }
    val fixed = feature != null && (feature.halfOpen || feature.separating || feature.occluding)
    val tabletop = feature?.horizontal == true && fixed
    val first = homeOnLeft || tabletop
    val extent = if (tabletop) h else width
    val start = when {
        tabletop -> requireNotNull(feature).top / density - topInset
        feature?.horizontal == false -> feature.left / density
        else -> (extent - 1) / 2
    }
    val end = when {
        tabletop -> requireNotNull(feature).bottom / density - topInset
        feature?.horizontal == false -> feature.right / density
        else -> start + 1
    }
    fun rect(at: Float, size: Float) =
        if (tabletop) PaneRect(0f, at, width, size) else PaneRect(at, 0f, size, h)
    val minimum = if (tabletop) 200f else 320f
    val usable = start >= minimum && extent - end >= minimum
    val compact = !tabletop && (width < minWidth || height < 480)
    if (compact || (fixed && !usable)) {
        // Even a single destination must stay clear of an occluding hinge.
        return PaneLayout(if (!fixed) full else if (start > extent - end) rect(0f, start) else rect(end, extent - end))
    }
    val gap = if (fixed) maxOf(1f, end - start) else 1f
    val room = extent - gap
    if (homeOnLeft && !fixed && !tabletop && fraction != null && fraction <= 0f) {
        return PaneLayout(full, secondary = null, divider = PaneRect(0f, 0f, 0f, h), tabletop = false, fixed = false)
    }
    val crease = if (usable) ((start + end - gap) / 2).coerceIn(0f, room) else room / 2
    val boundary = if (fixed || fraction == null) crease
        else if (homeOnLeft) room * homeFraction(fraction, room)
        else room * (1 - detailFraction(fraction, room))
    val before = rect(0f, boundary)
    val after = rect(boundary + gap, room - boundary)
    return PaneLayout(
        if (first) after else before,
        if (first) before else after, rect(boundary, gap), tabletop, fixed,
        crease = if (fixed || !usable || feature?.horizontal != false) null else if (first) crease else room - crease,
    )
}

/**
 * This layout with its divider under a finger, and the secondary [lane] dp wide. Under its readable width it keeps
 * that width and goes out past its edge, instead of wrapping its words ever narrower.
 */
internal fun PaneLayout.dragged(lane: Float): PaneLayout {
    val side = secondary ?: return this
    val line = divider ?: return this
    val shown = lane.coerceIn(0f, room)
    val gap = minOf(line.width, shown)
    val total = room + line.width
    val content = maxOf(shown, homeMinFraction(room) * room)
    if (side.x > primary.x) return copy(
        primary = primary.copy(width = total - shown - gap),
        divider = line.copy(x = total - shown - gap, width = gap),
        secondary = side.copy(x = total - shown, width = content),
    )
    return copy(
        primary = primary.copy(x = shown + gap, width = total - shown - gap),
        divider = line.copy(x = shown, width = gap),
        secondary = side.copy(x = shown - content, width = content),
    )
}

/** Where the panes and the lines between them are, in pixels. What lies outside the window is cut off. */
internal data class PaneArrangement(val panes: Map<Pane, IntRect>, val lines: List<IntRect>) {
    /** The line that's dragged. While Home comes in as a detail is pushed out there are two, and the detail's is the right one. */
    fun handle(home: Boolean): IntRect? = if (home) lines.firstOrNull() else lines.lastOrNull()
}

/** Edges are rounded, never widths, so neighbours that share one always meet. */
private fun PaneRect.pixels(density: Float) = IntRect(
    (x * density).roundToInt(), (y * density).roundToInt(), ((x + width) * density).roundToInt(), ((y + height) * density).roundToInt(),
)

internal fun PaneLayout.arrange(panes: Projection, density: Float, raised: Boolean = false): PaneArrangement {
    val side = secondary?.pixels(density)
    if (raised && side != null) return PaneArrangement(mapOf(panes.primary to side), emptyList())
    return PaneArrangement(
        buildMap {
            put(panes.primary, primary.pixels(density))
            if (panes.secondary != null && side != null) put(panes.secondary, side)
        },
        listOfNotNull(divider?.pixels(density)?.takeIf { it.width > 0 && it.height > 0 }),
    )
}

/** `[Home | Active | Detail]` in one row, seen through a window that shows two of them. */
internal class PaneStrip(private val home: PaneRect, private val beside: PaneRect, private val narrowed: PaneRect, private val detail: PaneRect) {
    /** [progress] is 0 with Home in view and 1 with the detail. Home and the detail only move, while what's between them also resizes. */
    fun at(progress: Float, density: Float): PaneArrangement {
        val p = progress.coerceIn(0f, 1f)
        fun between(from: Int, to: Int) = (from + (to - from) * p).roundToInt()
        val before = beside.pixels(density)
        val after = narrowed.pixels(density)
        val active = IntRect(between(before.left, after.left), before.top, between(before.right, after.right), before.bottom)
        val home = home.pixels(density).translate(IntOffset(active.left - before.left, 0))
        val detail = detail.pixels(density).translate(IntOffset(active.right - after.right, 0))
        return PaneArrangement(
            mapOf(Pane.Home to home, Pane.Active to active, Pane.Detail to detail),
            listOf(IntRect(home.right, active.top, active.left, active.bottom), IntRect(active.right, active.top, detail.left, active.bottom)),
        )
    }
}

/** The strip from [rest], Home beside what's open, to [open], a detail beside it. Null where a hinge or a missing pane is in the way. */
internal fun stripBetween(rest: PaneLayout, open: PaneLayout): PaneStrip? {
    if (rest.fixed || rest.tabletop || open.fixed || open.tabletop) return null
    val home = rest.secondary ?: return null
    val detail = open.secondary ?: return null
    if (home.x > rest.primary.x || detail.x < open.primary.x) return null
    return PaneStrip(home, rest.primary, open.primary, detail)
}
