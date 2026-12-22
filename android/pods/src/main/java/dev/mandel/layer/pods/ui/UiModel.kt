package dev.mandel.layer.pods.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.mandel.layer.pods.model.AddShowResult
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.FeedSortMode
import dev.mandel.layer.pods.model.LibraryExportResult
import dev.mandel.layer.pods.model.PodsController
import dev.mandel.layer.pods.model.SearchFilter
import kotlinx.coroutines.flow.MutableStateFlow

/** Home's three destinations, switched from the segmented pill under the search bar. */
enum class HomeTab(val label: String) { FEEDS("Feeds"), RECENT("Recent"), FOR_YOU("For You") }

/** Where the user is. Home is the app; the rest are one level deep. */
sealed interface Screen {
    data object Home : Screen
    data class Show(val feedId: String) : Screen
    /** One episode: notes, chapters, actions. Rows open it; their ▶ button plays instead. */
    data class EpisodeDetail(val feedId: String, val episodeId: String) : Screen
    data object Archived : Screen
}

/** What sheet or dialog is over the screen (one at a time; settings pages stack, see [UiModel.overlayStack]). */
sealed interface Overlay {
    /** Pages that stack: each is its own sheet, over the one that opened it. */
    sealed interface SettingsPage : Overlay

    data object Player : Overlay
    /** The sleep picker straight from the player deck, over any screen. */
    data object SleepTimer : Overlay
    /** The speed picker straight from the player deck, over any screen. */
    data object SpeedPicker : Overlay
    /** What's downloading, queued and failed (from the download strip or App Settings). */
    data object Downloads : Overlay
    /** [predicted]: opened from For You, so the sheet offers "Not now" (teaches the predictor). */
    data class EpisodeActions(val episode: Episode, val fromShow: Boolean, val predicted: Boolean = false) : Overlay
    data class ShowSettings(val feedId: String) : SettingsPage
    data class AppSettings(val focusSmartCache: Boolean = false) : SettingsPage
    /** Defaults for all shows. [fromFeedId]: the show whose settings opened it (its episode is the preview); null from App Settings. */
    data class GlobalDefaults(val fromFeedId: String? = null) : SettingsPage
    /** Feeds list or full backup, from App Settings. */
    data object ExportLibrary : SettingsPage
    /** Find a show to add. [initialQuery]: what was typed on Home, or the address from a podcast:// link. */
    data class AddShow(val initialQuery: String = "") : Overlay
    /** The inspectable taste profile behind For You (from its header). */
    data object TasteProfile : Overlay
    data class ConfirmDownload(val feedId: String, val episodes: List<Pair<String, String>>, val all: Boolean) : Overlay
}

/** A snackbar to show, with an optional action (Undo). */
data class Snack(val text: String, val action: String? = null, val onAction: (() -> Unit)? = null)

/**
 * UI state that outlives recreation (rotation, fold, text size). Data lives in PodsController.
 *
 * [stack] is the only navigation state. Folded, its top is the screen; unfolded
 * ([split]), [Split] draws the same stack as two halves. The two only differ in
 * how a tap or Back edits the stack.
 */
class UiModel : ViewModel() {
    val stack = mutableStateListOf<Screen>(Screen.Home)
    val top: Screen get() = stack.last()

    /** Two panes are showing; set by PodsRoot from the window width. */
    var split by mutableStateOf(false)

    /** Most recent transcript status wire value observed on the active Episode page (for Shake-to-Feedback). */
    @Volatile
    var transcriptStatus: String? = null

    // What the right half last showed beside Feeds, Recent and For You, so it comes back
    // with its tab and holds still when the lists re-rank.
    private var heldShow: HeldShow? = null
    private var heldEpisode: Screen.EpisodeDetail? = null
    private var heldRecentEpisode: Screen.EpisodeDetail? = null

    /** What's over the screen, bottom to top. Settings pages are all drawn, each over the last; anything else is alone. */
    val overlayStack = mutableStateListOf<Overlay>()

    /** The overlay on screen. Setting it replaces the whole stack; null closes everything. */
    var overlay: Overlay?
        get() = overlayStack.lastOrNull()
        set(value) { if (value == null) dismissOverlays() else openOverlay(value) }

    /** R8-safe human-readable label for the current screen or open overlay (for Shake-to-Feedback). */
    val currentScreenName: String
        get() = when (overlay) {
            Overlay.Player -> "Player"
            Overlay.SleepTimer -> "SleepTimer"
            Overlay.SpeedPicker -> "SpeedPicker"
            Overlay.Downloads -> "Downloads"
            is Overlay.EpisodeActions -> "EpisodeActions"
            is Overlay.ShowSettings -> "ShowSettings"
            is Overlay.AppSettings -> "AppSettings"
            is Overlay.GlobalDefaults -> "GlobalDefaults"
            Overlay.ExportLibrary -> "ExportLibrary"
            is Overlay.AddShow -> "AddShow"
            Overlay.TasteProfile -> "TasteProfile"
            is Overlay.ConfirmDownload -> "ConfirmDownload"
            null -> when (top) {
                Screen.Home -> tab.label
                is Screen.Show -> "Show"
                is Screen.EpisodeDetail -> "Episode"
                Screen.Archived -> "Archived"
            }
        }

    /** Open [o] by itself, over nothing but the screen. */
    fun openOverlay(o: Overlay) {
        if (overlayStack.toList() != listOf(o)) { overlayStack.clear(); overlayStack.add(o) }
        settleAddShow()
    }

    /** Open [o] over the current overlay, which closing it returns to. A double tap doesn't stack the same page twice. */
    fun pushOverlay(o: Overlay) { if (overlay != o) overlayStack.add(o) }

    /**
     * [o] went away, with anything opened from it; what's below stays. Does nothing
     * when [o] is already gone, so a sheet that finishes closing late never takes another with it.
     */
    fun closeOverlay(o: Overlay) {
        val i = overlayStack.lastIndexOf(o)
        if (i >= 0) overlayStack.removeRange(i, overlayStack.size)
        settleAddShow()
    }

    fun dismissOverlays() { overlayStack.clear(); settleAddShow() }

    private var addShow: AddShowModel? = null

    /** The state behind [o]: the same one after a fold or rotation, a new one for each opening. */
    fun addShowModel(o: Overlay.AddShow, c: PodsController): AddShowModel =
        addShow?.takeIf { it.opened == o } ?: AddShowModel(
            o, viewModelScope,
            find = { c.searchPodcasts(it) },
            add = { url, title, art -> c.addShowByUrl(url, title, art) },
            onAdded = { showAdded(it, c) },
        ).also { addShow?.close(); addShow = it }

    /** However the sheet went away, what it was doing stops. */
    private fun settleAddShow() {
        val m = addShow ?: return
        if (m.opened !in overlayStack) { m.close(); addShow = null }
    }

    private fun showAdded(r: AddShowResult.Success, c: PodsController) {
        dismissOverlays()
        openShow(r.feed.id)
        snack = when {
            !r.alreadySubscribed -> Snack("Added ${r.feed.title}")
            // It isn't on Home, so say where it is and offer to bring it back.
            r.feed.archived -> Snack(Fmt.inLibrary(r.feed), "Restore") { c.setFeedArchived(r.feed.id, false) }
            else -> Snack(Fmt.inLibrary(r.feed))
        }
    }

    /** An export is being prepared, so its button waits. */
    var exporting by mutableStateOf(false)
    /** The finished export while the system picker asks where to save it; kept here so folding meanwhile doesn't lose it. */
    var pendingExport: LibraryExportResult? = null

    var snack by mutableStateOf<Snack?>(null)

    /** Feeds (the default home), Recent (in-progress & played), or For You (unstarted predictions). */
    var tab by mutableStateOf(HomeTab.FEEDS)
        private set

    /** Each tab has its own right half, so switching lets go of whatever was open beside the other one. */
    fun selectTab(t: HomeTab) {
        if (t == tab) return
        tab = t
        go(listOf(Screen.Home))
    }

    // Scroll positions survive opening a show, searching and switching tabs (all dispose the list).
    val feedList = LazyListState()
    val feedGrid = LazyGridState()
    val recentList = LazyListState()
    val forYouList = LazyListState()
    val searchList = LazyListState()
    /** The sort the Feeds pane last drew, so only a *change* jumps back to the top. */
    var seenSort: FeedSortMode? = null

    // Search
    var query by mutableStateOf("")
        private set
    var filters by mutableStateOf<Set<SearchFilter>>(emptySet())
        private set
    var searchFocused by mutableStateOf(false)
    val queryFlow = MutableStateFlow("")
    val filterFlow = MutableStateFlow<Set<SearchFilter>>(emptySet())
    val searching: Boolean get() = query.isNotBlank() || filters.isNotEmpty()

    fun updateQuery(q: String) { query = q; queryFlow.value = q }
    fun toggleFilter(f: SearchFilter) {
        filters = if (f in filters) filters - f else filters + f
        filterFlow.value = filters
    }
    fun clearSearch() { updateQuery(""); filters = emptySet(); filterFlow.value = emptySet() }

    // Multi-select on a show page: episode ids of [selectionFeed].
    var selectionFeed by mutableStateOf<String?>(null)
        private set
    var selected by mutableStateOf<Set<String>>(emptySet())
        private set
    val selecting: Boolean get() = selected.isNotEmpty()

    /** The show being selected in is on screen (not underneath an episode, after folding), so Back acts on the selection. */
    val selectionShown: Boolean
        get() {
            val show = Screen.Show(selectionFeed ?: return false)
            return selecting && (top == show || (split && Split.left(stack) == show))
        }

    fun toggleSelect(feedId: String, episodeId: String) {
        // Selecting in a show the right half picked by itself opens it for real, so folding keeps the selection on screen.
        if (split && Split.isPicked(stack)) go(Split.lists(stack) + Screen.Show(feedId))
        if (selectionFeed != feedId) { selectionFeed = feedId; selected = emptySet() }
        selected = if (episodeId in selected) selected - episodeId else selected + episodeId
    }
    fun selectAll(feedId: String, ids: Collection<String>) { selectionFeed = feedId; selected = ids.toSet() }
    fun clearSelection() { selected = emptySet(); selectionFeed = null }

    // ---- the two halves ----

    /** Both halves for the current stack. [feeds] in Home's order, [predicted] best first, [recent] in display order, [playing]: the loaded episode's show. */
    fun panes(
        feeds: List<String>,
        predicted: List<Screen.EpisodeDetail>,
        playing: String?,
        recent: List<Screen.EpisodeDetail> = emptyList(),
        playingEpisode: Screen.EpisodeDetail? = null,
    ): SplitPanes = Split.resolve(
        stack = stack,
        tab = tab,
        feeds = feeds,
        predicted = predicted,
        playing = playing,
        heldShow = heldShow,
        heldEpisode = heldEpisode,
        recent = recent,
        heldRecentEpisode = heldRecentEpisode,
        playingEpisode = playingEpisode,
    )

    /** Screens that may come back to the right half, so their scroll positions are kept. */
    val held: List<Screen>
        get() = listOfNotNull(heldShow?.let { Screen.Show(it.feedId) }, heldEpisode, heldRecentEpisode).distinct()

    /** Remember what was just drawn on the right, so the next pick keeps it. */
    fun hold(right: Screen?, playing: String?) {
        when (right) {
            is Screen.Show -> {
                val same = heldShow?.takeIf { it.feedId == right.feedId }
                if (same == null || same.guess) {
                    heldShow = HeldShow(right.feedId, guess = Split.isPicked(stack) && right.feedId != playing)
                }
            }
            is Screen.EpisodeDetail -> if (Split.left(stack) == Screen.Home) when (tab) {
                HomeTab.RECENT -> heldRecentEpisode = right
                HomeTab.FOR_YOU -> heldEpisode = right
                HomeTab.FEEDS -> {}
            }
            else -> {}
        }
    }

    // ---- navigation ----

    /** The stack becomes [to]. Nothing is written when it already is, so a double tap changes nothing. */
    private fun go(to: List<Screen>) {
        clearSelection()
        if (stack.toList() != to) { stack.clear(); stack.addAll(to) }
        holdOpened()
    }

    /** A show you opened yourself is the one that stays beside Home, folded or not. */
    private fun holdOpened() {
        val show = stack.lastOrNull { it is Screen.Show } as? Screen.Show ?: return
        heldShow = HeldShow(show.feedId)
    }

    fun open(s: Screen) {
        clearSelection()
        when {
            s == Screen.Home -> { stack.clear(); stack.add(Screen.Home) }
            s == top -> {} // a double tap doesn't stack the same page twice
            else -> stack.add(s)
        }
        holdOpened()
    }

    /** Unfolded, a show replaces whatever is beside the list instead of piling up. */
    fun openShow(feedId: String) {
        if (split) go(Split.lists(stack) + Screen.Show(feedId)) else open(Screen.Show(feedId))
    }

    /**
     * Unfolded, an episode slides its show into the left half and replaces any
     * episode already open. From For You and search ([besideHome]) the list
     * keeps the left half instead.
     */
    fun openEpisode(feedId: String, episodeId: String, besideHome: Boolean = false) {
        val ep = Screen.EpisodeDetail(feedId, episodeId)
        when {
            !split -> open(ep)
            besideHome -> go(listOf(Screen.Home, ep))
            else -> go(Split.lists(stack) + Screen.Show(feedId) + ep)
        }
    }

    fun openArchived() {
        if (split) go(listOf(Screen.Home, Screen.Archived)) else open(Screen.Archived)
    }

    /**
     * A show from its episode's page. Folded: when that show is the page just
     * below, go back to it (keeping its scroll) instead of stacking a second
     * copy. Unfolded: the show takes the left half and the episode stays.
     */
    fun openShowFrom(feedId: String, episodeId: String) {
        if (split) { openEpisode(feedId, episodeId); return }
        val below = stack.getOrNull(stack.lastIndex - 1)
        if (top is Screen.EpisodeDetail && below == Screen.Show(feedId)) back() else open(Screen.Show(feedId))
    }

    /** Archived or unsubscribed: its pages go, wherever they are in the stack. */
    fun onFeedRemoved(feedId: String) {
        if (selectionFeed == feedId) clearSelection()
        stack.removeAll { (it is Screen.Show && it.feedId == feedId) || (it is Screen.EpisodeDetail && it.feedId == feedId) }
        if (heldShow?.feedId == feedId) heldShow = null
        if (heldEpisode?.feedId == feedId) heldEpisode = null
        if (heldRecentEpisode?.feedId == feedId) heldRecentEpisode = null
    }

    /** What Back steps out of: the left half, or the one screen. */
    private val backFrom: Screen get() = if (split) Split.left(stack) else top
    val homeShown: Boolean get() = backFrom == Screen.Home

    /** Whether Back has anything to undo here; when not, the system leaves the app. */
    val canGoBack: Boolean get() = selectionShown || !homeShown || searching || searchFocused || tab != HomeTab.FEEDS

    /**
     * Back: selection first, then search, then one level up, then For You →
     * Feeds. False when there's nothing to undo here. Unfolded, Home | Show is
     * already the top level: the show on the right isn't a step to undo.
     */
    fun back(): Boolean {
        val from = backFrom
        when {
            selectionShown -> clearSelection()
            from == Screen.Home && searching -> clearSearch()
            split && from is Screen.Show -> go(Split.lists(stack) + from)
            split && from == Screen.Archived -> go(listOf(Screen.Home))
            !split && stack.size > 1 -> {
                stack.removeAt(stack.lastIndex)
                // Selected beside an episode, then folded: Back from the episode returns to the selection.
                if (!selectionShown) clearSelection()
            }
            tab != HomeTab.FEEDS -> selectTab(HomeTab.FEEDS)
            else -> return false
        }
        return true
    }
}
