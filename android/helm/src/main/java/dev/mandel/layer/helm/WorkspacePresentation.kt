package dev.mandel.layer.helm

internal sealed interface ArtifactFileSource : java.io.Serializable {
    data class Stored(val fileId: String) : ArtifactFileSource
    data class Linux(val relativePath: String) : ArtifactFileSource
}

internal sealed interface ArtifactTarget : java.io.Serializable {
    val chatId: String
    data class File(override val chatId: String, val source: ArtifactFileSource) : ArtifactTarget
    data class Chart(override val chatId: String, val entryId: String, val blockIndex: Int) : ArtifactTarget
}

/** At most one companion can occupy the secondary lane. */
internal sealed interface CompanionPane {
    data class Artifact(val target: ArtifactTarget) : CompanionPane
    data class SideChat(val chatId: String) : CompanionPane
    data object Board : CompanionPane
    data class Screen(val chatId: String) : CompanionPane
}

internal enum class Lanes { Threads, Companion, Home }
internal enum class CompanionPreference { Auto, Closed, Board, Screen }
internal enum class Foreground { Conversation, Board, Screen }

/** One return target for a deliberate switch, never a history of roster selections. */
internal data class Workspace(
    val rootId: String,
    val chatId: String = rootId,
    val preference: CompanionPreference = CompanionPreference.Auto,
    val foreground: Foreground = Foreground.Conversation,
    val returnTo: Foreground? = null,
    val returnChat: String? = null,
    val sideOpen: Boolean = false,
    val sideId: String? = null,
    val artifact: ArtifactTarget? = null,
) : java.io.Serializable {
    // Preserve the underlying destination and its return target through folding and recreation.
    fun openSide(id: String? = null) = copy(artifact = null, sideOpen = true, sideId = id)
    fun openArtifact(target: ArtifactTarget) = copy(artifact = target)
    fun closeArtifact() = copy(artifact = null)
    fun closeSide() = copy(sideOpen = false, sideId = null)

    fun resolveCompanion(activeBoard: Boolean, live: Boolean, boardWasVisible: Boolean = false): CompanionPane? = when {
        artifact != null -> CompanionPane.Artifact(artifact)
        sideOpen -> CompanionPane.SideChat(chatId)
        preference == CompanionPreference.Closed -> null
        preference == CompanionPreference.Board -> CompanionPane.Board
        // An already visible active Board wins over a newly launched screen.
        preference == CompanionPreference.Auto && activeBoard && boardWasVisible -> CompanionPane.Board
        live -> CompanionPane.Screen(chatId)
        activeBoard || chatId != rootId || returnTo == Foreground.Board -> CompanionPane.Board
        else -> null
    }

    /** A null roster is still loading. Only a completed projection can invalidate a selection. */
    fun reconcile(summary: GroupSummary?): Workspace =
        if (summary != null && chatId != rootId && summary.members.none { it.chatId == chatId })
            selectMember(rootId) else this

    fun compactDestination(live: Boolean) =
        if (sideOpen || artifact != null || foreground == Foreground.Screen && !live) Foreground.Conversation else foreground

    fun openBoard(replacingScreen: Boolean = false) = closeSide().copy(
        artifact = null, chatId = returnChat ?: chatId,
        preference = CompanionPreference.Board, foreground = Foreground.Board,
        returnTo = when {
            preference == CompanionPreference.Board -> returnTo
            replacingScreen && returnChat == null -> Foreground.Screen
            else -> null
        }, returnChat = null,
    )

    fun selectMember(id: String) = closeSide().copy(
        artifact = null, chatId = id, preference = CompanionPreference.Board, foreground = Foreground.Conversation,
        returnTo = returnTo?.takeIf { it == Foreground.Screen }, returnChat = null,
    )

    fun openStage(fromBoard: Boolean = false, id: String = chatId) = closeSide().copy(
        artifact = null, chatId = id, preference = CompanionPreference.Screen, foreground = Foreground.Screen,
        returnTo = if (fromBoard) Foreground.Board else null,
        returnChat = chatId.takeIf { fromBoard && it != id },
    )

    fun toggleBoard(split: Boolean, boardVisible: Boolean, replacingScreen: Boolean = false) =
        if (split && boardVisible) closeCompanion() else openBoard(replacingScreen = replacingScreen)

    fun closeCompanion() = when {
        artifact != null -> closeArtifact()
        sideOpen -> closeSide()
        else -> Workspace(rootId, chatId, CompanionPreference.Closed)
    }

    fun screenEnded(): Workspace = when {
        artifact != null -> closeArtifact().screenEnded().copy(artifact = artifact)
        sideOpen -> closeSide().screenEnded().let { if (it.chatId == chatId) it.openSide(sideId) else it }
        preference == CompanionPreference.Screen && returnTo == Foreground.Board -> Workspace(rootId).selectMember(returnChat ?: chatId)
        preference == CompanionPreference.Screen -> Workspace(rootId, chatId)
        foreground == Foreground.Screen -> copy(foreground = Foreground.Conversation)
        else -> this
    }

    fun navigateBack(split: Boolean, live: Boolean): Workspace? = when {
        artifact != null -> closeArtifact()
        sideOpen -> closeSide()
        !split && compactDestination(live) == Foreground.Board -> Workspace(rootId)
        preference == CompanionPreference.Screen && returnTo == Foreground.Board -> screenEnded()
        !split && compactDestination(live) == Foreground.Screen -> Workspace(rootId, chatId)
        split && chatId != rootId && preference == CompanionPreference.Screen && live -> Workspace(rootId).selectMember(chatId)
        chatId != rootId -> if (split) selectMember(rootId) else Workspace(rootId).openBoard()
        split && preference == CompanionPreference.Board && returnTo == Foreground.Screen && live -> Workspace(rootId).openStage()
        else -> null
    }
}

/** Bounds in window pixels, retained even for a zero-thickness crease. */
internal data class Posture(
    val left: Int, val top: Int, val right: Int, val bottom: Int,
    val horizontal: Boolean, val halfOpen: Boolean, val separating: Boolean, val occluding: Boolean,
)

internal const val SIDEBAR = 0.26f
internal const val BALANCED = 0.5f
internal const val COLLAPSE_AT = 0.08f
internal const val MIN_PRIMARY_DP = 220f

internal fun settleFraction(
    fraction: Float,
    minOpen: Float = 0.16f,
    maxOpen: Float = BALANCED,
    collapseAt: Float = COLLAPSE_AT,
): Float = if (fraction < collapseAt) 0f else fraction.coerceIn(minOpen.coerceAtMost(maxOpen), maxOpen)

internal data class PaneRect(val x: Float, val y: Float, val width: Float, val height: Float)
internal data class PaneLayout(
    val primary: PaneRect,
    val secondary: PaneRect? = null,
    val divider: PaneRect? = null,
    val tabletop: Boolean = false,
    val fixed: Boolean = false,
    val center: Float = BALANCED,
) {
    val split get() = secondary != null

    /** Let the lower editor temporarily use the upper display if the IME covers its half. */
    fun raiseEditor(imeHeight: Float, primaryFocused: Boolean) =
        tabletop && primaryFocused && primary.height - imeHeight < 160f

    /** Which horizontal edges of the primary pane sit on the outer edges of the window. */
    fun primaryScreenEdges(screenWidth: Float): Pair<Boolean, Boolean> =
        if (screenWidth <= 0f) false to false
        else (primary.x <= 1f) to (primary.x + primary.width >= screenWidth - 1f)
}

/**
 * Rectangles in dp relative to the status-bar inset content. Secondary is the resizable lane:
 * threads on the left, a companion on the right, or either above a tabletop crease.
 * A null fraction means balanced on the actual crease, which can be off center.
 * A separating fold is a physical constraint. A flat crease is just a snap target.
 */
internal fun resolvePaneLayout(
    width: Float, height: Float, minWidth: Float, threads: Boolean, fraction: Float? = null,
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
    val first = threads || tabletop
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
    val crease = if (usable) ((start + end - gap) / 2).coerceIn(0f, room) else room / 2
    val center = if (first) crease / room else 1 - crease / room
    val balancedSide = if (first) crease else room - crease
    val maxSide = if (threads) balancedSide else (room - MIN_PRIMARY_DP).coerceAtLeast(balancedSide)
    val side = when {
        fixed -> balancedSide
        fraction == null -> balancedSide
        fraction <= 0f -> 0f
        else -> (room * fraction).coerceIn(0f, maxSide)
    }
    val boundary = if (first) side else room - side
    val before = rect(0f, boundary)
    val after = rect(boundary + gap, room - boundary)
    return PaneLayout(
        if (!fixed && side == 0f) full else if (first) after else before,
        if (first) before else after, rect(boundary, gap), tabletop, fixed, center,
    )
}
