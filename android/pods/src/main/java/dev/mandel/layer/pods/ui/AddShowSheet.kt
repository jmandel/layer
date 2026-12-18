package dev.mandel.layer.pods.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mandel.layer.pods.model.AddShowResult
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.PodcastSearchResult
import dev.mandel.layer.pods.rss.AddShowInput
import dev.mandel.layer.pods.rss.FeedDiscovery
import dev.mandel.layer.pods.sync.Keys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * One opening of the Add show sheet. [UiModel] keeps it, so folding or rotating never loses what was
 * typed or a check in flight; closing the sheet cancels both the search and the check.
 */
@Stable
class AddShowModel(
    val opened: Overlay.AddShow,
    private val scope: CoroutineScope,
    private val find: suspend (String) -> Result<List<PodcastSearchResult>>,
    private val add: suspend (url: String, title: String?, artworkUrl: String?) -> AddShowResult,
    private val debounceMs: Long = 300L,
    private val onAdded: (AddShowResult.Success) -> Unit,
) {
    var text by mutableStateOf("")
        private set
    var input by mutableStateOf<AddShowInput>(AddShowInput.Empty)
        private set

    /** Stays up while the next query is on its way. */
    var results by mutableStateOf<List<PodcastSearchResult>>(emptyList())
        private set
    /** The query [results] answer; null until one has. */
    var resultsFor by mutableStateOf<String?>(null)
        private set
    var searching by mutableStateOf(false)
        private set
    var searchFailed by mutableStateOf(false)
        private set
    /** A new answer is a new list, so it starts at its top. */
    var list by mutableStateOf(LazyListState())
        private set

    /** The address being checked; only one at a time. */
    var checking by mutableStateOf<String?>(null)
        private set
    var failure by mutableStateOf<AddShowResult.Failure?>(null)
        private set
    /** Quiet informational notice (e.g. Spotify link resolved to public directory matches). */
    var notice by mutableStateOf<String?>(null)
        private set

    private var searchJob: Job? = null
    private var checkJob: Job? = null

    init { edit(opened.initialQuery, wait = 0L) }

    /** Typing also cancels a check: it was for the old words. */
    fun edit(raw: String, wait: Long = debounceMs) {
        if (raw == text) return
        text = raw
        failure = null
        notice = null
        cancelCheck()
        val next = FeedDiscovery.classifyInput(raw)
        if (next == input) return // only spacing changed
        input = next
        if (next is AddShowInput.Search) search(next.query, wait)
        else {
            searchJob?.cancel()
            searching = false
            searchFailed = false
            results = emptyList()
            resultsFor = null
        }
    }

    /** Go on the keyboard, or Retry. */
    fun searchNow() {
        val query = (input as? AddShowInput.Search)?.query ?: return
        if (searching || resultsFor != query) search(query, 0L)
    }

    private fun search(query: String, wait: Long) {
        searchJob?.cancel()
        searching = true
        searchFailed = false
        searchJob = scope.launch {
            delay(wait)
            val found = find(query)
            ensureActive()
            searching = false
            found.onSuccess { shows ->
                results = shows.filter { it.feedUrl.isNotBlank() }.distinctBy { it.feedUrl }
                resultsFor = query
                list = LazyListState()
            }.onFailure {
                results = emptyList()
                resultsFor = null
                searchFailed = true
            }
        }
    }

    /** Checks the feed and adds it only if it works. A second tap while one is running does nothing. */
    fun check(url: String, title: String? = null, artworkUrl: String? = null) {
        if (checking != null) return
        failure = null
        notice = null
        checking = url
        checkJob = scope.launch {
            val result = add(url, title, artworkUrl)
            ensureActive()
            checking = null
            when (result) {
                is AddShowResult.Success -> onAdded(result)
                is AddShowResult.SearchMatches -> {
                    searchJob?.cancel()
                    searching = false
                    searchFailed = false
                    text = result.query
                    input = AddShowInput.Search(result.query)
                    results = result.results.filter { it.feedUrl.isNotBlank() }.distinctBy { it.feedUrl }
                    resultsFor = result.query
                    list = LazyListState()
                    notice = result.message
                }
                is AddShowResult.Failure -> failure = result
            }
        }
    }

    fun cancelCheck() {
        checkJob?.cancel()
        checking = null
    }

    fun close() {
        searchJob?.cancel()
        cancelCheck()
    }
}

/**
 * Finds a show that's already here, archived or not, by feed address. A show that never loaded
 * (no episodes, no art) doesn't count, so adding it again can repair it.
 */
class LibraryIndex(feeds: List<Feed>) {
    private val working = feeds.filter { it.episodeCount > 0 || it.imageUrl.isNotBlank() }
    private val byId = working.associateBy { it.id }
    private val byAddress = working.filter { it.url.isNotBlank() }.associateBy { FeedDiscovery.canonicalFeedUrl(it.url) }

    fun find(url: String): Feed? = byId[Keys.feed(url)] ?: byAddress[FeedDiscovery.canonicalFeedUrl(url)]
}

/**
 * Add a show by name or address, from one field. A feed is checked before it's added, and everything
 * that happens is said in here (a snackbar would sit behind the scrim). The sheet is always full
 * height, so its top never moves as results and the keyboard come and go.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddShowSheet(a: Actions, o: Overlay.AddShow) {
    val m = remember(o) { a.vm.addShowModel(o, a.c) }
    val home by a.c.homeState.collectAsState()
    val archived by a.c.archivedFeeds.collectAsState()
    val library = remember(home.feeds, archived) { LibraryIndex(home.feeds + archived) }
    // Home's search field lets go, so its keyboard doesn't come back over the show that opens.
    val screenFocus = LocalFocusManager.current
    LaunchedEffect(Unit) { screenFocus.clearFocus() }

    fun open(feed: Feed) { a.dismiss(); a.openShow(feed.id) }
    fun submitAddress(url: String) {
        val known = library.find(url)
        if (known != null) open(known) else { a.tick(); m.check(url) }
    }

    ModalBottomSheet(
        onDismissRequest = { a.dismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        modifier = Modifier.statusBarsPadding().padding(top = 8.dp),
    ) {
        val sheetFocus = LocalFocusManager.current
        // Insets the sheet already applied are consumed, so each still counts once.
        Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
            Text(
                "Add a show", style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp).semantics { heading() },
            )
            Spacer(Modifier.height(8.dp))
            AddShowField(m) {
                sheetFocus.clearFocus()
                when (val input = m.input) {
                    is AddShowInput.Url -> submitAddress(input.normalizedUrl)
                    is AddShowInput.Search -> m.searchNow()
                    else -> {}
                }
            }
            Spacer(Modifier.height(8.dp))
            Hairline(active = m.searching || m.checking != null, fraction = null)
            StatusRow(m) { a.tick(); m.cancelCheck() }
            NoticeBanner(m.notice)
            FailureBanner(m.failure) { m.edit(it, wait = 0L) }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                when (val input = m.input) {
                    is AddShowInput.Url -> {
                        val known = remember(library, input) { library.find(input.normalizedUrl) }
                        if (known != null) KnownShowRow(known) { open(known) }
                        else AddressCard(input.displayUrl, enabled = m.checking == null) { submitAddress(input.normalizedUrl) }
                    }
                    is AddShowInput.Search -> SearchBody(a, m, input.query, library, ::open)
                    else -> PaneState(
                        "Find a show", "Search by name, or paste its feed or web address.", Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

/** The same pill as Home's search. */
@Composable
private fun AddShowField(m: AddShowModel, onGo: () -> Unit) {
    val focus = remember { FocusRequester() }
    // Opened with something to look at, the keyboard stays out of its way.
    LaunchedEffect(m) { if (m.text.isEmpty()) focus.requestFocus() }
    TextField(
        value = m.text,
        onValueChange = { m.edit(it) },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).focusRequester(focus),
        placeholder = { Text("Show name or address", maxLines = 1) },
        leadingIcon = { Icon(if (m.input is AddShowInput.Url) Icons.Rounded.Link else Icons.Rounded.Search, null) },
        trailingIcon = if (m.text.isEmpty()) null else ({
            IconButton(onClick = { m.edit(""); focus.requestFocus() }) { Icon(Icons.Rounded.Clear, "Clear") }
        }),
        singleLine = true,
        shape = RoundedCornerShape(28.dp),
        colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { onGo() }),
    )
}

/** The hairline in words, and the way out of a check. Always takes its height. */
@Composable
private fun StatusRow(m: AddShowModel, onCancel: () -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 24.dp, end = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    val checking = m.checking != null
    Text(
        Fmt.addShowStatus(checking, m.searching, m.results.size),
        style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
        color = if (checking || m.searching) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
    )
    if (checking) TextButton(onClick = onCancel) { Text("Cancel") }
}

/** Quiet informational banner (e.g. Spotify link resolved to public directory matches). */
@Composable
private fun NoticeBanner(message: String?) {
    var last by remember { mutableStateOf(message) }
    if (message != null) last = message
    AnimatedVisibility(visible = message != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        val text = last ?: return@AnimatedVisibility
        Surface(
            color = MaterialTheme.colorScheme.tertiaryContainer, contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
            shape = TileShape, modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
        ) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Info, null, Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
                Text(
                    text, style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }
}

/** Why a feed wasn't added, above the list so it shows however far that is scrolled. Keeps its words while it closes. */
@Composable
private fun FailureBanner(failure: AddShowResult.Failure?, onSearch: (String) -> Unit) {
    var last by remember { mutableStateOf(failure) }
    if (failure != null) last = failure
    AnimatedVisibility(visible = failure != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        val f = last ?: return@AnimatedVisibility
        val query = f.suggestedSearchQuery?.trim()?.takeIf { f.canSuggestSearch && it.isNotEmpty() }
        Surface(
            color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = TileShape, modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
        ) {
            Column(Modifier.padding(top = 12.dp, bottom = if (query == null) 12.dp else 0.dp)) {
                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.ErrorOutline, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(12.dp))
                    Text(
                        f.message, style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                if (query != null) TextButton(
                    onClick = { onSearch(query) },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer),
                    modifier = Modifier.align(Alignment.End).padding(end = 4.dp).heightIn(min = 48.dp),
                ) { Text("Search for it") }
            }
        }
    }
}

@Composable
private fun SearchBody(a: Actions, m: AddShowModel, query: String, library: LibraryIndex, onOpen: (Feed) -> Unit) {
    when {
        m.results.isNotEmpty() -> LazyColumn(state = m.list, contentPadding = PaddingValues(bottom = 12.dp), modifier = Modifier.fillMaxSize()) {
            items(m.results, key = { it.feedUrl }, contentType = { "result" }) { show ->
                val known = remember(library, show.feedUrl) { library.find(show.feedUrl) }
                ResultRow(show, known, checking = m.checking) {
                    when {
                        m.checking != null -> {}
                        known != null -> onOpen(known)
                        else -> {
                            a.tick()
                            m.check(show.feedUrl, show.title.ifBlank { null }, show.artworkUrl.ifBlank { null })
                        }
                    }
                }
            }
        }
        m.searching -> {} // the hairline and status line say so
        m.searchFailed -> PaneState(
            "Can't search right now", "Check your connection, or paste the show's feed address.", Modifier.fillMaxSize(),
            action = "Retry", primary = true, onAction = { m.searchNow() },
        )
        m.resultsFor == query -> PaneState(
            "No shows found", "Nothing matches \"$query\". Try fewer words, or paste the show's feed address.", Modifier.fillMaxSize(),
        )
    }
}

/** One show from search: tap adds it, or opens it when it's already here. The one being checked is tinted. */
@Composable
private fun ResultRow(show: PodcastSearchResult, known: Feed?, checking: String?, onClick: () -> Unit) {
    val title = show.title.ifBlank { Fmt.host(show.feedUrl) }
    val subtitle = Fmt.searchResultSubtitle(show)
    val mine = checking == show.feedUrl
    TwoLineRow(
        title = title, subtitle = subtitle,
        modifier = if (checking != null) Modifier.semantics { disabled() } else Modifier,
        tinted = mine, dim = checking != null && !mine,
        description = listOf(title, subtitle, known?.let { Fmt.inLibrary(it) }.orEmpty()).filter { it.isNotBlank() }.joinToString(", "),
        onClick = onClick, onClickLabel = if (known != null) "Open show" else "Add show",
        leading = { Artwork(show.artworkUrl, title, it) },
    ) { if (known != null) LibraryBadge(known.archived) else AddGlyph() }
}

/** The pasted address is a show that's already here. */
@Composable
private fun KnownShowRow(feed: Feed, onClick: () -> Unit) = TwoLineRow(
    title = feed.title, subtitle = Fmt.inLibrary(feed), onClick = onClick, onClickLabel = "Open show",
    leading = { Artwork(feed.imageUrl, feed.title, it) },
) { LibraryBadge(feed.archived) }

/** The one thing to do with a pasted address. */
@Composable
private fun AddressCard(address: String, enabled: Boolean = true, onClick: () -> Unit) = Surface(
    onClick = onClick, enabled = enabled, shape = TileShape, color = MaterialTheme.colorScheme.surfaceContainerHigh,
    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
) {
    Row(Modifier.heightIn(min = 72.dp).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        IconTile(Icons.Rounded.Link, Modifier.size(48.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("Check & add", style = MaterialTheme.typography.bodyLarge)
            Text(
                address, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        AddGlyph()
    }
}

/** Stands in for art on rows that aren't a show. */
@Composable
internal fun IconTile(icon: ImageVector, modifier: Modifier) = Box(
    modifier.background(MaterialTheme.colorScheme.secondaryContainer, ArtShape), contentAlignment = Alignment.Center,
) { Icon(icon, null, tint = MaterialTheme.colorScheme.onSecondaryContainer) }

/** Only a glyph: the whole row or card is the target. */
@Composable
private fun AddGlyph() = Box(
    Modifier.size(40.dp).background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape), contentAlignment = Alignment.Center,
) { Icon(Icons.Rounded.Add, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary) }

@Composable
private fun LibraryBadge(archived: Boolean) = Row(
    Modifier.background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(50)).padding(start = 8.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    val tint = MaterialTheme.colorScheme.onSecondaryContainer
    Icon(if (archived) Icons.Rounded.Archive else Icons.Rounded.Check, null, Modifier.size(16.dp), tint = tint)
    Spacer(Modifier.width(4.dp))
    Text(if (archived) "Archived" else "Added", style = MaterialTheme.typography.labelMedium, color = tint, maxLines = 1)
}
