package dev.mandel.layer.helm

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

internal fun detailFraction(value: Float, room: Float): Float {
    val min = maxOf(.35f, 240f / room).coerceAtMost(.5f)
    return value.coerceIn(min, 1f - min)
}

internal fun homeMinFraction(room: Float): Float =
    maxOf(.35f, 240f / room).coerceAtMost(.5f)

/** Home on the left can slide all the way to 0 (collapsed) so the active chat takes the full screen. */
internal fun homeFraction(value: Float, room: Float): Float =
    value.coerceIn(0f, 1f - homeMinFraction(room))

/** On release, snap into collapsed (0) if dragged past halfway under the readable minimum, else back to minimum. */
internal fun snapHomeFraction(value: Float, room: Float): Float {
    val clamped = homeFraction(value, room)
    val min = homeMinFraction(room)
    return when {
        clamped < min * .55f -> 0f
        clamped < min -> min
        else -> clamped
    }
}

/** Home beside something else leaves that the wider part. */
internal const val HOME_RAIL = .38f

/** Home's share beside an open destination, null for the default, and the one it had before it was hidden. */
internal data class HomeRail(val fraction: Float? = null, val reopen: Float? = null) : java.io.Serializable {
    /** For [resolvePaneLayout]. Beside the Deck, Home has its half. */
    fun beside(active: Boolean): Float? = if (active) fraction ?: HOME_RAIL else null
    fun toggled() = if (fraction == 0f) HomeRail(reopen, reopen) else HomeRail(0f, fraction)
    /** Under the owner's finger, which may be on its way to hiding it. */
    fun dragged(to: Float) = copy(fraction = to)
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
) {
    val split get() = secondary != null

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
    )
}
