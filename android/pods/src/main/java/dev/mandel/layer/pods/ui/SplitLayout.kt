package dev.mandel.layer.pods.ui

/** What the two halves show. [right] is null only when there is nothing at all to show (no shows yet). */
data class SplitPanes(val left: Screen, val right: Screen?)

/**
 * The show the right half picks (or last showed) while Home has nothing opened.
 * [guess]: just the first in the list, so the playing show replaces it as soon as there is one.
 */
data class HeldShow(val feedId: String, val guess: Boolean = false)

/**
 * The unfolded layout as pure functions of the navigation stack (no Android,
 * unit-tested on the JVM). Folded, the screen is the top of the stack. Unfolded,
 * the same stack draws as two halves, so folding and unfolding never move you:
 *
 *     [Home]                    Home    | the playing show, else the first (For You: the top pick)
 *     [Home, Show]              Home    | Show
 *     [Home, Show, Episode]     Show    | Episode
 *     [Home, Episode]           Home    | Episode      (opened from For You or search)
 *     [Home, Archived, Show]    Archived | Show
 */
object Split {
    /** Two panes from here up: an unfolded Fold is ~673 dp, the cover screen and phones are under 420. */
    const val MIN_WIDTH_DP = 664f

    /** Anything narrower than the narrowest phone is half of a Fold (~336 dp) and uses tighter spacing. */
    const val HALF_PANE_DP = 360f

    fun isSplit(widthDp: Float): Boolean = widthDp >= MIN_WIDTH_DP

    fun isHalfPane(widthDp: Float): Boolean = widthDp < HALF_PANE_DP

    private fun isList(s: Screen) = s == Screen.Home || s == Screen.Archived

    /** The lists of shows under everything else: [Home], or [Home, Archived]. */
    fun lists(stack: List<Screen>): List<Screen> = stack.filter(::isList)

    /** Nothing is opened on top of Home or Archived, so the right half is picked for you. */
    fun isPicked(stack: List<Screen>): Boolean = isList(stack.last())

    /** The left half: the list the right half was opened from. An episode's is its show, unless it came straight from Home. */
    fun left(stack: List<Screen>): Screen {
        val top = stack.last()
        return if (top is Screen.EpisodeDetail && stack.getOrNull(stack.lastIndex - 1) != Screen.Home) Screen.Show(top.feedId)
        else stack.last(::isList)
    }

    /**
     * The show beside Home when none was opened. What's [held] stays put while lists re-sort and
     * playback moves on, as long as the show is still there; a mere guess yields to what's playing.
     */
    fun pickShow(held: HeldShow?, playing: String?, feeds: List<String>): HeldShow? {
        val kept = held?.takeIf { it.feedId in feeds }
        return when {
            kept != null && !kept.guess -> kept
            playing != null && playing in feeds -> HeldShow(playing)
            kept != null -> kept
            else -> feeds.firstOrNull()?.let { HeldShow(it, guess = true) }
        }
    }

    /** The held episode while it's still listed or is the one playing, else the first. */
    fun pickEpisode(
        held: Screen.EpisodeDetail?,
        listed: List<Screen.EpisodeDetail>,
        playing: Screen.EpisodeDetail? = null,
    ): Screen.EpisodeDetail? = held?.takeIf { it in listed || it == playing } ?: listed.firstOrNull()

    fun resolve(
        stack: List<Screen>,
        tab: HomeTab,
        feeds: List<String>,
        predicted: List<Screen.EpisodeDetail>,
        playing: String?,
        heldShow: HeldShow? = null,
        heldEpisode: Screen.EpisodeDetail? = null,
        recent: List<Screen.EpisodeDetail> = emptyList(),
        heldRecentEpisode: Screen.EpisodeDetail? = null,
        playingEpisode: Screen.EpisodeDetail? = null,
    ): SplitPanes {
        val top = stack.last()
        val picked = if (top != Screen.Home || feeds.isEmpty()) null else when (tab) {
            HomeTab.FEEDS -> null
            HomeTab.RECENT -> pickEpisode(heldRecentEpisode, recent, playingEpisode)
            HomeTab.FOR_YOU -> pickEpisode(heldEpisode, predicted, playingEpisode)
        }
        val right = when {
            !isPicked(stack) -> top
            picked != null -> picked
            else -> pickShow(heldShow, playing, feeds)?.let { Screen.Show(it.feedId) }
        }
        return SplitPanes(left(stack), right)
    }
}

/**
 * The player deck's second row, in dp: speed | −10 ⏯ +30 | sleep / dismiss.
 * Play is dead centre, and the two flanks share what the transport leaves.
 * From [Split.HALF_PANE_DP] up the transport is full size; half a Fold trades
 * 8 dp of play and some air around it for flanks that still fit their pills.
 */
data class DeckMetrics(
    val playWidth: Float,
    /** Between ⏯ and each skip. */
    val gap: Float,
    /** What one side of the transport has to itself. */
    val flank: Float,
    /** Tighter padding inside the sleep pill. */
    val tight: Boolean,
) {
    private val pillChrome get() = if (tight) 34f else 40f

    /** "↺ Ad" fits: 40 dp of padding and icon, ~18 dp of text. Huge text on half a Fold drops the icon, never the word. */
    fun adIconFits(fontScale: Float) = flank >= EDGE + 40f + 18f * fontScale

    /** The sleep countdown goes under its moon when the pill can't sit beside it (and beside dismiss, when paused). */
    fun sleepStacked(left: String, canDismiss: Boolean, fontScale: Float): Boolean {
        val pill = pillChrome + (if (left.length <= 3) 30f else 48f) * fontScale
        return flank < pill + if (canDismiss) TOUCH else EDGE
    }

    /** Dismiss beside a running sleep timer: half a pane's flank splits evenly between the two. */
    val dismissWidth: Float get() = if (tight) minOf(TOUCH, flank / 2f) else TOUCH

    companion object {
        /** The deck's content edge, flush with the 16 dp list rails above it. */
        const val EDGE = 16f
        const val TOUCH = 48f

        fun of(widthDp: Float): DeckMetrics {
            val tight = Split.isHalfPane(widthDp)
            val play = if (tight) 56f else 64f
            val buttons = play + TOUCH * 2
            // Transport spacing gives way first on a narrow cover, so a flank keeps room for two touch targets.
            val gap = if (tight) 2f else ((widthDp - TOUCH * 4 - buttons) / 2).coerceIn(8f, 12f)
            return DeckMetrics(play, gap, flank = (widthDp - buttons - gap * 2) / 2, tight = tight)
        }
    }
}

/** Where the snackbar floats. All pixel values are measured up from the bottom of the keyboard-padded window. */
object SnackbarSpot {
    /** Clearance above the screen edge (clears gesture handle) or above tappable system buttons / taskbar. */
    const val EDGE_DP = 16
    /** Clearance above a visible dock (player deck, download strip, selection bar) or the keyboard. */
    const val GAP_DP = 8
    /** Horizontal margin matching Home's 12 dp outer gutter. */
    const val GUTTER_DP = 12
    /** Material 3 maximum snackbar container width. */
    const val MAX_WIDTH_DP = 600

    /** [dock] already includes its own navigation bar inset. The window is already raised by [ime]. */
    fun bottom(dock: Int, tappable: Int, ime: Int, edge: Int, gap: Int): Int =
        maxOf(dock + gap, tappable + edge - ime)

    fun maxWidth(pane: Int, gutter: Int, cap: Int): Int = (pane - 2 * gutter).coerceIn(0, cap)
}
