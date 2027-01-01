package dev.mandel.layer.pods.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mandel.layer.pods.art.ArtworkCache
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedSortMode
import dev.mandel.layer.pods.model.FeedViewMode
import dev.mandel.layer.pods.model.HomeState
import dev.mandel.layer.pods.model.LayerSyncMode
import dev.mandel.layer.pods.model.PredictionsState
import dev.mandel.layer.pods.model.SearchFilter
import dev.mandel.layer.pods.model.SearchResults
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce

/** Wall-clock now, ticking once a minute (relative times, suggestions). */
@Composable
fun rememberMinute(): Long {
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(60_000 - value % 60_000)
        }
    }
    return now
}

/**
 * Home: the pill search, the three-tab pill (Feeds | Recent | For You) with
 * the current tab's controls (sort + Tiles/List on Feeds, Smart Cache pill on
 * For You, clean direct list on Recent), and the chosen pane. Typing replaces
 * all panes with search across shows and every episode.
 * [detail] is what the right half shows when unfolded; its tile or row is marked.
 */
@OptIn(FlowPreview::class)
@Composable
fun HomeScreen(a: Actions, bottom: PaddingValues, detail: Screen? = null) {
    val vm = a.vm
    val home by a.c.homeState.collectAsState()
    val recent by a.c.recentState.collectAsState()
    val predictions by a.c.predictionsState.collectAsState()
    val now = rememberMinute()

    // The status bar keeps its own opaque band; the header slides away beneath it (§13).
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        var userTriggeredRefresh by remember { mutableStateOf(false) }
        var lastHandledRunSeq by remember { mutableStateOf(home.refresh.runSeq) }
        LaunchedEffect(home.refresh.active, home.refresh.runSeq) {
            if (!home.refresh.active && home.refresh.runSeq != lastHandledRunSeq) {
                lastHandledRunSeq = home.refresh.runSeq
                if (userTriggeredRefresh) {
                    userTriggeredRefresh = false
                    Fmt.homeRefreshFailedMessage(home.refresh)?.let { a.snack(it) }
                }
            }
        }
        val refreshHome: () -> Unit = {
            a.tick()
            userTriggeredRefresh = true
            a.c.refreshLikelyUpdated {
                userTriggeredRefresh = false
                a.snack("No new episodes expected", "Check all") {
                    a.tick()
                    userTriggeredRefresh = true
                    a.c.refreshAll(expedited = true)
                }
            }
        }
        val status = Fmt.homeStatus(home, now)
        val shownTab = if (home.feeds.isEmpty()) HomeTab.FEEDS else vm.tab
        // Whichever list is under the header right now, so the header reopens at its top.
        val position = when {
            vm.searching -> vm.searchList.scrollPosition()
            shownTab == HomeTab.FEEDS && home.viewMode == FeedViewMode.TILES -> vm.feedGrid.scrollPosition()
            shownTab == HomeTab.FEEDS -> vm.feedList.scrollPosition()
            shownTab == HomeTab.RECENT -> vm.recentList.scrollPosition()
            else -> vm.forYouList.scrollPosition()
        }
        val chrome = rememberScrollAwayChrome(
            // Typing, or holding a query or filter: the search stays put (§13).
            pinned = vm.searchFocused || vm.searching,
            resetKey = if (vm.searching) "search" else shownTab to home.viewMode,
            list = position,
        )
        ScrollAwayLayout(
            chrome, Modifier.fillMaxWidth().weight(1f),
            header = {
                Column(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PillSearch(
                            query = vm.query, count = home.totalFeedCount.takeIf { it > 0 } ?: home.feeds.size,
                            refreshing = false, modifier = Modifier.weight(1f),
                            onFocus = { vm.searchFocused = it }, onRefresh = refreshHome,
                            onChange = vm::updateQuery,
                        )
                        Spacer(Modifier.width(4.dp))
                        IconButton(
                            onClick = { a.tick(); a.appSettings() },
                            modifier = Modifier.size(48.dp),
                        ) {
                            PodsIcon(
                                PodsIcons.Settings,
                                contentDescription = "Settings and feeds",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    HomeStatusLine(status)
                    if (vm.searchFocused || vm.searching) FilterChips(vm)
                    else if (home.feeds.isNotEmpty()) ControlsRow(a, home, predictions)
                }
            },
            // One Indicator Per Fact: the 2 dp hairline owns refresh progress, and stays in view as the header leaves.
            edge = { ActivityHairline(home) },
        ) { top ->
            val pad = PaddingValues(top = top, bottom = bottom.calculateBottomPadding())
            if (vm.searching) {
                val results by remember { a.c.observeSearch(vm.queryFlow.debounce(120), vm.filterFlow) }.collectAsState(SearchResults())
                SearchList(a, results, home, now, pad, detail)
            } else AnimatedContent(
                targetState = shownTab,
                transitionSpec = { EnterTransition.None togetherWith ExitTransition.None },
                label = "tab",
            ) { tab ->
                when (tab) {
                    HomeTab.FEEDS -> FeedsPane(
                        a, home, now, pad,
                        onRefresh = refreshHome,
                        activeFeed = when (detail) {
                            is Screen.Show -> detail.feedId
                            is Screen.EpisodeDetail -> detail.feedId
                            else -> null
                        },
                    )
                    HomeTab.RECENT -> RecentPane(
                        a, recent, now, pad,
                        onRefresh = refreshHome,
                        detail = detail,
                    )
                    HomeTab.FOR_YOU -> ForYouPane(
                        a, predictions, home.refresh.active || predictions.isRefreshing, now, pad,
                        onRefresh = refreshHome,
                        detail = detail,
                    )
                }
            }
        }
    }
}

/** Feed refresh only; download progress belongs to the strip at the bottom (One Indicator Per Fact). */
@Composable
private fun ActivityHairline(home: HomeState) {
    val r = home.refresh
    if (r.active) Hairline(true, if (r.total > 0) r.fraction else null)
    else Hairline(false, null)
}

/** One scrolling line, like the chips on a show page, so four of them never push the results down. */
@Composable
private fun FilterChips(vm: UiModel) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for ((f, label) in listOf(
            SearchFilter.STARRED to "Starred", SearchFilter.IN_PROGRESS to "In progress",
            SearchFilter.PLAYED to "Played", SearchFilter.DOWNLOADED to "Downloaded",
        )) {
            val on = f in vm.filters
            // 32 dp chip, 48 dp target (§5).
            FilterChip(
                selected = on, onClick = { vm.toggleFilter(f) }, label = { Text(label) },
                leadingIcon = if (on) ({ PodsIcon(PodsIcons.Check, null, Modifier.size(FilterChipDefaults.IconSize)) }) else null,
                modifier = Modifier.minimumInteractiveComponentSize(),
            )
        }
    }
}

// ---- controls row ----

/**
 * Three-tab pill (Feeds | Recent | For You) on its own equal-width row with the
 * active tab's controls cleanly underneath; collapses onto a single row at >= 640 dp.
 * Guarantees zero text clipping or squishing across 336 dp (half an unfolded Fold)
 * and 360–412 dp (folded cover screen).
 */
@Composable
private fun ControlsRow(a: Actions, home: HomeState, p: PredictionsState) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val pad = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 6.dp)
    if (maxWidth >= 640.dp) Row(pad, verticalAlignment = Alignment.CenterVertically) {
        HomeTabs(a, Modifier.width(320.dp))
        Spacer(Modifier.width(12.dp))
        Row(
            Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) { TabControls(a, home, p) }
    } else Column(pad) {
        HomeTabs(a, Modifier.fillMaxWidth())
        if (a.vm.tab != HomeTab.RECENT) Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) { TabControls(a, home, p) }
    }
}

@Composable
private fun HomeTabs(a: Actions, modifier: Modifier) {
    val vm = a.vm
    SegPill(
        HomeTab.entries, vm.tab, { if (vm.tab != it) { a.tick(); vm.selectTab(it) } },
        label = { it.label }, modifier = modifier, fill = true, compact = true,
    ) { t, sel ->
        Text(
            t.label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (sel) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun RowScope.TabControls(a: Actions, home: HomeState, p: PredictionsState) {
    when (a.vm.tab) {
        HomeTab.FEEDS -> {
            // Only the sort label gives way, and only at very large text.
            SortChip(home.sortMode, Modifier.weight(1f, fill = false)) { a.tick(); a.c.setFeedSortMode(it) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                AddShowButton { a.addShow() }
                Spacer(Modifier.width(4.dp))
                SegPill(
                    FeedViewMode.entries, home.viewMode,
                    { if (it != home.viewMode) { a.tick(); a.c.setFeedViewMode(it) } },
                    label = { it.label }, compact = true,
                ) { m, sel ->
                    PodsIcon(
                        if (m == FeedViewMode.TILES) PodsIcons.GridView else PodsIcons.ViewList,
                        null, Modifier.size(20.dp),
                        tint = if (sel) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        HomeTab.RECENT -> {}
        HomeTab.FOR_YOU -> {
            TasteProfileButton { a.tick(); a.vm.openOverlay(Overlay.TasteProfile) }
            CachePill(p, Modifier.weight(1f, fill = false)) { a.tick(); a.appSettings(focusSmartCache = true) }
        }
    }
}

/** A 42 dp circle matching the chips beside it, in a 48 dp target. */
@Composable
private fun AddShowButton(onClick: () -> Unit) = Box(
    Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick),
    contentAlignment = Alignment.Center,
) {
    Box(Modifier.size(42.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape), contentAlignment = Alignment.Center) {
        PodsIcon(PodsIcons.Add, "Add show", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
    }
}

/** A row of segments in one rounded track; the selected one fills with secondaryContainer. Each segment has a >=48 dp touch target. [fill]: equal widths across [modifier]. */
@Composable
private fun <T> SegPill(
    options: List<T>, selected: T, onSelect: (T) -> Unit, label: (T) -> String,
    modifier: Modifier = Modifier, fill: Boolean = false, compact: Boolean = false,
    content: @Composable (T, Boolean) -> Unit,
) {
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
    Row(
        modifier.heightIn(min = 48.dp)
            .drawBehind {
                val trackH = 42.dp.toPx().coerceAtMost(size.height)
                drawRoundRect(
                    color = trackColor,
                    topLeft = Offset(0f, (size.height - trackH) / 2f),
                    size = Size(size.width, trackH),
                    cornerRadius = CornerRadius(trackH / 2f),
                )
            }
            .padding(horizontal = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (o in options) {
            val sel = o == selected
            val bg by animateColorAsState(if (sel) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent, tween(180), label = "seg")
            Box(
                (if (fill) Modifier.weight(1f) else Modifier.widthIn(min = 48.dp))
                    .heightIn(min = 48.dp)
                    .clip(CircleShape)
                    .selectable(selected = sel, role = Role.Tab, onClick = { onSelect(o) })
                    .semantics { contentDescription = label(o) },
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    (if (fill) Modifier.fillMaxWidth() else Modifier)
                        .heightIn(min = 36.dp)
                        .clip(CircleShape)
                        .background(bg)
                        .padding(horizontal = if (compact) 10.dp else 14.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) { content(o, sel) }
            }
        }
    }
}

/** "A–Z": one tap opens the four sorts; the current one is checked. 48 dp touch target around a sleek 42 dp chip. */
@Composable
private fun SortChip(mode: FeedSortMode, modifier: Modifier = Modifier, onSort: (FeedSortMode) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        Box(
            Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp)
                .clip(CircleShape)
                .clickable(onClickLabel = "Change sort") { open = true }
                .semantics { contentDescription = "Sorted ${mode.label}" },
            contentAlignment = Alignment.Center,
        ) {
            Row(
                Modifier.heightIn(min = 42.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(start = 12.dp, end = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PodsIcon(PodsIcons.Sort, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(6.dp))
                Text(
                    mode.label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (m in FeedSortMode.entries) DropdownMenuItem(
                text = { Text(Fmt.sortName(m)) },
                leadingIcon = { if (m == mode) PodsIcon(PodsIcons.Check, null) else Spacer(Modifier.size(24.dp)) },
                onClick = { open = false; if (m != mode) onSort(m) },
            )
        }
    }
}


// ---- Feeds pane ----

@Composable
private fun FeedsPane(a: Actions, home: HomeState, now: Long, bottom: PaddingValues, onRefresh: () -> Unit, activeFeed: String?) {
    val vm = a.vm
    if (home.feeds.isEmpty()) {
        LazyColumn(contentPadding = bottom, modifier = Modifier.fillMaxSize()) {
            item(key = "welcome", contentType = "welcome") {
                Welcome(a, home, Modifier.fillMaxWidth())
            }
        }
        return
    }
    // A new sort starts at the top; otherwise only keep pinned to 0 when strictly at index 0, offset 0 (M6).
    LaunchedEffect(home.sortMode) {
        val changed = vm.seenSort != null && vm.seenSort != home.sortMode
        vm.seenSort = home.sortMode
        if (changed) { vm.feedGrid.scrollToItem(0); vm.feedList.scrollToItem(0) }
    }
    val head = home.feeds.firstOrNull()?.id
    LaunchedEffect(head) {
        if (home.viewMode == FeedViewMode.TILES) {
            if (vm.feedGrid.firstVisibleItemIndex == 0 && vm.feedGrid.firstVisibleItemScrollOffset == 0 && !vm.feedGrid.isScrollInProgress) {
                vm.feedGrid.scrollToItem(0)
            }
        } else if (vm.feedList.firstVisibleItemIndex == 0 && vm.feedList.firstVisibleItemScrollOffset == 0 && !vm.feedList.isScrollInProgress) {
            vm.feedList.scrollToItem(0)
        }
    }
    val showAccess = home.sync.mode == LayerSyncMode.OFFERED && !home.layerCardDismissed
    PodsPullToRefresh(refreshing = home.refresh.active, onRefresh = onRefresh) {
        when (home.viewMode) {
            FeedViewMode.TILES -> BoxWithConstraints(Modifier.fillMaxSize()) {
                val cols = Fmt.tileColumns(maxWidth.value)
                val gap = Fmt.tileGap(maxWidth.value).dp
                LazyVerticalGrid(
                    columns = GridCells.Fixed(cols), state = vm.feedGrid, modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 6.dp + bottom.calculateTopPadding(), bottom = bottom.calculateBottomPadding()),
                    horizontalArrangement = Arrangement.spacedBy(gap), verticalArrangement = Arrangement.spacedBy(gap + 2.dp),
                ) {
                    if (showAccess) item(key = "access", span = { GridItemSpan(maxLineSpan) }, contentType = "access") { AccessCard(a, Modifier) }
                    items(home.feeds, key = { "t-" + it.id }, contentType = { "tile" }) { f -> FeedTile(a, f, Modifier.animateItem(), active = f.id == activeFeed) }
                }
            }
            FeedViewMode.LIST -> LazyColumn(state = vm.feedList, contentPadding = bottom, modifier = Modifier.fillMaxSize()) {
                if (showAccess) item(key = "access", contentType = "access") { AccessCard(a, Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) }
                items(home.feeds, key = { "f-" + it.id }, contentType = { "show" }) { f -> ShowRow(a, f, now, Modifier.animateItem(), active = f.id == activeFeed) }
            }
        }
    }
}

/**
 * A show in Tiles mode: big rounded art with a small unplayed count in the
 * corner, and a single-line title underneath so every grid row shares the same
 * vertical pitch. Presses sink slightly. The show open in the right half
 * ([active]) wears a ring, set off from its art by a hairline of background so
 * it reads on any cover.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FeedTile(a: Actions, f: Feed, modifier: Modifier = Modifier, active: Boolean = false) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.95f else 1f, spring(dampingRatio = 0.6f, stiffness = 900f), label = "press")
    Column(
        modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(TileShape)
            .combinedClickable(
                interactionSource = interaction, indication = LocalIndication.current,
                onClickLabel = "Open", onClick = { a.openShow(f.id) },
                onLongClick = { a.tick(); a.showSettings(f.id) },
            )
            .semantics {
                contentDescription = f.title + if (f.unplayedCount > 0) ", ${f.unplayedCount} unplayed" else ""
                if (active) selected = true
            },
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
            Artwork(f.imageUrl, f.title, Modifier.fillMaxSize(), shape = TileShape, size = ArtworkCache.TILE)
            if (active) Box(
                Modifier.fillMaxSize()
                    .border(3.dp, MaterialTheme.colorScheme.primary, TileShape)
                    .border(5.dp, MaterialTheme.colorScheme.background, TileShape),
            )
            if (f.unplayedCount > 0) CountBadge(f.unplayedCount, Modifier.align(Alignment.TopEnd).padding(if (active) 8.dp else 6.dp), onArt = true)
        }
        Text(
            f.title, style = MaterialTheme.typography.bodyMedium,
            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            minLines = 1, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 2.dp, end = 2.dp, top = 6.dp, bottom = 2.dp),
        )
    }
}

/**
 * First run (or all shows archived): warm, complete standalone layout anchored from the top so
 * optional Layer status arriving below never shifts the title or primary actions (UX Manifesto §3, §11).
 */
@Composable
private fun Welcome(a: Actions, home: HomeState, modifier: Modifier = Modifier) = Column(
    modifier.padding(start = 32.dp, end = 32.dp, top = 56.dp, bottom = 24.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    Text(
        "Your shows, without the ads",
        style = MaterialTheme.typography.titleLarge,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(8.dp))
    Text(
        "Find a show by name, or bring your shows from another podcast app.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(24.dp))
    val buttonModifier = Modifier.widthIn(max = 320.dp).fillMaxWidth().heightIn(min = 48.dp)
    FilledTonalButton(onClick = { a.addShow() }, modifier = buttonModifier) {
        Text("Add a show")
    }
    Spacer(Modifier.height(10.dp))
    OutlinedButton(onClick = { a.act.startLibraryImport() }, modifier = buttonModifier) {
        Text("Import library")
    }
    if (home.archivedCount > 0) {
        Spacer(Modifier.height(6.dp))
        TextButton(onClick = { a.vm.openArchived() }) {
            Text("View archived shows")
        }
    }
    when (home.sync.mode) {
        LayerSyncMode.STANDALONE -> {}
        LayerSyncMode.OFFERED -> {
            Spacer(Modifier.height(24.dp))
            Text(
                "Already use Layer? Your shows and progress can sync here.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(4.dp))
            TextButton(onClick = { a.act.requestLayer() }) {
                Text("Connect Layer")
            }
        }
        LayerSyncMode.CONNECTED -> {
            Spacer(Modifier.height(24.dp))
            when {
                home.sync.stale || home.sync.error != null -> Text(
                    "Can't reach Layer sync right now. You can still add shows here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                !home.sync.feedsSynced -> {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Getting your shows from Layer…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                else -> Text(
                    "No shows in Layer yet. Shows you add here will sync.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/** Optional Layer connect card when Layer is installed but not yet connected; stays dismissed once closed. */
@Composable
private fun AccessCard(a: Actions, modifier: Modifier) = OutlinedCard(modifier.fillMaxWidth()) {
    Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "Sync shows and progress with Layer",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = { a.act.requestLayer() }) { Text("Connect") }
        IconButton(
            onClick = {
                a.tick()
                a.c.dismissLayerCard()
                a.snack("You can connect Layer anytime in Settings")
            },
            modifier = Modifier.size(48.dp),
        ) {
            PodsIcon(PodsIcons.Close, "Dismiss", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SearchList(a: Actions, r: SearchResults, home: HomeState, now: Long, bottom: PaddingValues, detail: Screen?) {
    val feedsById = remember(home.feeds) { home.feeds.associateBy { it.id } }
    val playing = rememberNowPlaying(a.c)
    val display by a.c.episodeDisplayPrefs.collectAsState()
    // With a filter on, the show may well be in the library, so there's nothing to offer.
    val canAdd = a.vm.filters.isEmpty()
    // Results for the filters that are on now; until they arrive nothing is said to be missing (§2).
    val settled = r.activeFilters == a.vm.filters && (r.query == a.vm.query.trim() || r.query == a.vm.query)
    val onlyStars = a.vm.query.isBlank() && a.vm.filters == setOf(SearchFilter.STARRED)
    LazyColumn(state = a.vm.searchList, contentPadding = bottom, modifier = Modifier.fillMaxSize()) {
        if (r.feeds.isEmpty() && r.episodes.isEmpty() && settled) {
            item(key = "empty", contentType = "notice") {
                PaneState(
                    title = if (onlyStars) "No starred episodes yet" else "No matches",
                    subtitle = when {
                        onlyStars -> "Star an episode from its page or a long press, and it shows up here."
                        a.vm.query.isBlank() -> "No episodes match these filters"
                        canAdd -> "Nothing in your library matches \"${a.vm.query.trim()}\""
                        else -> "Nothing matches \"${a.vm.query.trim()}\" with these filters"
                    },
                    modifier = Modifier.fillMaxWidth().fillParentMaxHeight(0.65f),
                    action = if (canAdd && a.vm.query.isNotBlank()) "Add a show" else null, primary = true,
                    onAction = { a.addShow(a.vm.query.trim()) },
                )
            }
        }
        items(r.feeds, key = { "sf-" + it.id }, contentType = { "show" }) { f -> ShowRow(a, f, now, active = detail == Screen.Show(f.id)) }
        // Only episodes mention it. Follows the results, not the keystrokes, so it doesn't blink while typing.
        if (canAdd && r.feeds.isEmpty() && r.episodes.isNotEmpty() && r.query.isNotBlank()) {
            item(key = "add", contentType = "add") {
                TwoLineRow(
                    title = "Add a show", subtitle = "Find \"${r.query.trim()}\"",
                    onClick = { a.addShow(a.vm.query.trim()) },
                    leading = { IconTile(PodsIcons.Add, it) },
                )
            }
        }
        if (r.episodes.isNotEmpty()) {
            item(key = "eps", contentType = "header") {
                Text(
                    "Episodes", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
                )
            }
            items(r.episodes, key = { "se-" + it.mediaId }, contentType = { "episode" }) { ep ->
                val feed = feedsById[ep.feedId]
                EpisodeRow(
                    a, ep, feed?.imageUrl, feed?.title ?: ep.showTitle, now, playing.isCurrent(ep), playing.playing, display,
                    loading = playing.loading,
                    subtitle = listOf(feed?.title ?: ep.showTitle, Fmt.episodeMeta(ep, now, display = display)).filter { it.isNotBlank() }.joinToString(" · "),
                    selecting = false, selected = false, onSelect = null, fromShow = false,
                    active = detail == Screen.EpisodeDetail(ep.feedId, ep.id),
                )
            }
        }
    }
}

/** Archived shows: out of the main list, still synced; long-press or tap restores. */
@Composable
fun ArchivedScreen(a: Actions, bottom: PaddingValues, detail: Screen? = null) {
    val archived by a.c.archivedFeeds.collectAsState()
    val now = rememberMinute()
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.statusBarsPadding().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { a.vm.back() }) { PodsIcon(PodsIcons.ArrowBack, "Back") }
            Text("Archived", style = MaterialTheme.typography.titleLarge)
        }
        if (archived.isEmpty()) {
            PaneState(
                title = "Nothing archived",
                subtitle = "Archive a show from its settings to tuck it away here.",
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        } else {
            LazyColumn(contentPadding = bottom, modifier = Modifier.fillMaxWidth().weight(1f)) {
                items(archived, key = { it.id }) { f ->
                    TwoLineRow(
                        title = f.title, subtitle = Fmt.showSubtitle(f, now), active = detail == Screen.Show(f.id),
                        onClick = { a.openShow(f.id) }, onLongClick = { a.showSettings(f.id) },
                        leading = { m -> Artwork(f.imageUrl, f.title, m) },
                    ) {
                        TextButton(onClick = {
                            a.c.setFeedArchived(f.id, false)
                            a.snack("Restored ${f.title}")
                        }) { Text("Restore") }
                    }
                }
            }
        }
    }
}
