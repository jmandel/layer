package dev.mandel.layer.pods.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.FeedSortMode
import dev.mandel.layer.pods.model.SearchFilter
import kotlinx.coroutines.flow.MutableStateFlow

/** Home's two destinations, switched from the controls row under the search pill. */
enum class HomeTab(val label: String) { FEEDS("Feeds"), FOR_YOU("For You") }

/** Where the user is. Home is the app; the rest are one level deep. */
sealed interface Screen {
    data object Home : Screen
    data class Show(val feedId: String) : Screen
    data object Archived : Screen
}

/** What sheet or dialog is over the screen (one at a time). */
sealed interface Overlay {
    data object Player : Overlay
    /** [predicted]: opened from For You, so the sheet offers "Not now" (teaches the predictor). */
    data class EpisodeActions(val episode: Episode, val fromShow: Boolean, val predicted: Boolean = false) : Overlay
    data class ShowSettings(val feedId: String) : Overlay
    data object AppSettings : Overlay
    data object AddByUrl : Overlay
    data class ConfirmDownload(val feedId: String, val episodes: List<Pair<String, String>>, val all: Boolean) : Overlay
}

/** A snackbar to show, with an optional action (Undo). */
data class Snack(val text: String, val action: String? = null, val onAction: (() -> Unit)? = null)

/** UI state that outlives recreation (rotation, fold, text size). Data lives in PodsController. */
class UiModel : ViewModel() {
    val stack = mutableStateListOf<Screen>(Screen.Home)
    val top: Screen get() = stack.last()

    var overlay by mutableStateOf<Overlay?>(null)
    var snack by mutableStateOf<Snack?>(null)

    /** Feeds (the default home) or For You (predicted episodes). */
    var tab by mutableStateOf(HomeTab.FEEDS)

    // Scroll positions survive opening a show and switching tabs (both dispose the list).
    val feedList = LazyListState()
    val feedGrid = LazyGridState()
    val forYouList = LazyListState()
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

    fun toggleSelect(feedId: String, episodeId: String) {
        if (selectionFeed != feedId) { selectionFeed = feedId; selected = emptySet() }
        selected = if (episodeId in selected) selected - episodeId else selected + episodeId
    }
    fun selectAll(feedId: String, ids: Collection<String>) { selectionFeed = feedId; selected = ids.toSet() }
    fun clearSelection() { selected = emptySet(); selectionFeed = null }

    fun open(s: Screen) {
        clearSelection()
        if (s == Screen.Home) { stack.clear(); stack.add(Screen.Home) } else stack.add(s)
    }

    /** Back: selection first, then search, then the screen stack, then For You → Feeds. False when there's nothing to undo here. */
    fun back(): Boolean = when {
        selecting -> { clearSelection(); true }
        top == Screen.Home && searching -> { clearSearch(); true }
        stack.size > 1 -> { stack.removeAt(stack.lastIndex); clearSelection(); true }
        tab != HomeTab.FEEDS -> { tab = HomeTab.FEEDS; true }
        else -> false
    }
}
