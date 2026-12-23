package dev.mandel.layer.scroll.ui

import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.Space
import dev.mandel.layer.scroll.ScrollController
import dev.mandel.layer.scroll.model.FeedFilter
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.XBridgeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Timeline(
    controller: ScrollController,
    actions: PostActions,
    images: ImageCache,
    now: Long,
    savedKeys: Set<String>,
    saved: Boolean,
    onSaved: (Boolean) -> Unit,
    selected: String?,
) {
    var filter by rememberSaveable { mutableStateOf(FeedFilter.ALL) }
    var query by rememberSaveable { mutableStateOf("") }
    SideEffect {
        controller.debugTab = if (saved) "Saved" else "Feed"
        controller.debugFilter = filter.label
    }
    val lists = FeedFilter.entries.associateWith { rememberLazyListState() }
    val archiveList = rememberLazyListState()
    val list = if (saved) archiveList else lists.getValue(filter)
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    var height by remember(saved, density) {
        mutableStateOf(with(density) { (if (saved) 64.dp else 56.dp).roundToPx() })
    }
    val barHeight = with(density) { height.toDp() }
    val context = LocalContext.current
    val exploration = context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true
    val chrome = remember(list, height) { CollapsingChrome(height.toFloat()) }
    val pinned = exploration || (saved && query.isNotEmpty())
    SideEffect { chrome.pinned = pinned }
    LaunchedEffect(chrome, pinned) {
        if (pinned) chrome.show()
        snapshotFlow { list.isScrollInProgress }.collectLatest {
            if (!it) chrome.settle(!list.canScrollBackward)
        }
    }
    val xState by controller.x.xState.collectAsState()
    val connected = xState != XBridgeState.SIGNED_OUT
    val refreshing by controller.feed.bskyRefreshing.collectAsState()
    val busy = refreshing || xState == XBridgeState.SYNCING
    var pulled by remember { mutableStateOf(false) }
    val refresh: () -> Unit = {
        controller.feed.refreshBluesky()
        if (connected) actions.bridge?.refreshHome()
    }
    LaunchedEffect(busy) { if (!busy) pulled = false }
    val failed by controller.loadFailed.collectAsState()
    Box(Modifier.fillMaxSize().clipToBounds().nestedScroll(chrome.connection)) {
        when {
            failed -> Box(Modifier.align(Alignment.Center)) {
                Button(onClick = controller::retryHydration) { Text("Retry loading local data") }
            }
            saved -> SavedPane(controller, list, actions, images, query, savedKeys, barHeight, now, selected)
            else -> {
                val pull = rememberPullToRefreshState()
                PullToRefreshBox(
                    isRefreshing = pulled && busy, state = pull,
                    onRefresh = { pulled = true; refresh() },
                    indicator = {
                        PullToRefreshDefaults.Indicator(
                            state = pull, isRefreshing = pulled && busy,
                            modifier = Modifier.align(Alignment.TopCenter).padding(top = barHeight),
                        )
                    },
                ) {
                    key(filter) {
                        SourceFeed(controller, list, filter, actions, images, savedKeys, selected, now, barHeight, busy, connected)
                    }
                }
            }
        }
        val bar = Modifier.onSizeChanged { height = it.height }.graphicsLayer { translationY = chrome.offsetPx }
        if (saved) {
            SavedChromeBar(query, savedKeys.size, 16.dp, { onSaved(false) }, {
                query = it
                scope.launch { list.scrollToItem(0) }
            }, bar)
        } else {
            FeedChromeBar(
                filter, savedKeys.size, 16.dp,
                onSelectFilter = { filter = it },
                onTapTitle = { if (list.canScrollBackward) scope.launch { list.scrollToItem(0) } else refresh() },
                onRefresh = refresh,
                onOpenSaved = { onSaved(true) },
                onOpenAccounts = { actions.accounts = true },
                modifier = bar,
            )
        }
    }
}

@Composable
internal fun SourceFeed(
    controller: ScrollController,
    list: LazyListState,
    filter: FeedFilter,
    actions: PostActions,
    images: ImageCache,
    savedKeys: Set<String>,
    selected: String?,
    now: Long,
    barHeight: Dp,
    busy: Boolean,
    connected: Boolean,
) {
    val threads by controller.feed.threads.collectAsState()
    val posts = threads.posts
    val visible = remember(posts, filter) {
        when (filter) {
            FeedFilter.ALL -> posts
            FeedFilter.X -> posts.filter { it.network == Network.X }
            FeedFilter.BLUESKY -> posts.filter { it.network == Network.BLUESKY }
        }
    }
    val feed = controller.feed
    val session by feed.bskySession.collectAsState()
    val loaded by controller.loaded.collectAsState()
    val more by controller.repo.more.collectAsState()
    val gaps by controller.feedGaps.collectAsState()
    val anchors by controller.savedReadingAnchors.collectAsState()
    val global by controller.caughtUpMs.collectAsState()
    val anchor = anchors[filter.name]
    var restored by remember { mutableStateOf(list.canScrollBackward) }
    val wantsAnchor = !restored && anchor != null && visible.none { it.postKey == threads.anchor(anchor.topPostId) }
    val nearEnd by remember(list, visible.size) {
        derivedStateOf { (list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= visible.size - 25 }
    }
    LaunchedEffect(more, loaded, threads.source.size, wantsAnchor, nearEnd) {
        if (loaded && more && (wantsAnchor || nearEnd)) withContext(Dispatchers.IO) { controller.repo.loadOlder() }
    }
    val bsky = session != null && filter != FeedFilter.X
    val showX = filter != FeedFilter.BLUESKY
    val cursor by feed.bskyCursor.collectAsState()
    val xLoading by controller.x.xLoadingMore.collectAsState()
    val bskyLoading by feed.bskyLoadingMore.collectAsState()
    val drift by controller.x.xDriftWarning.collectAsState()
    FeedList(
        selected?.let(threads::anchor), list, visible, threads, savedKeys, anchor?.caughtUpMs?.takeIf { it > 0 } ?: global,
        loaded, filter.name,
        gapsByAfterPostId = remember(gaps, bsky, threads) {
            if (bsky) gaps.filter { it.cursor.isNotBlank() }.groupBy { threads.anchor(it.afterPostId) } else emptyMap()
        },
        fillingGapIds = feed.fillingGapIds.collectAsState().value,
        onFillGap = feed::fillGap,
        restorePending = loaded && !restored,
        restoreAnchor = { controller.savedReadingAnchors.value[filter.name] },
        onAnchorRestored = { restored = true },
        onRecordReadingPosition = controller::recordReadingPosition,
        initialLoading = busy || more,
        hasAnyAccount = bsky || (showX && connected),
        xDrift = showX && drift,
        cachedMore = more,
        canLoadMoreBsky = bsky && cursor != null && !more,
        canLoadMoreX = showX && connected && !more,
        loadingMore = (bsky && bskyLoading) || (showX && xLoading),
        images = images, gutter = 16.dp, topPadding = barHeight, bottomPadding = 16.dp, nowMs = now,
        onOpenXBanner = { actions.openX() },
        onConnectBluesky = { actions.accounts = true },
        onSignInX = { actions.openX(true) },
        onLoadMoreBluesky = feed::loadMoreBluesky,
        onLoadMoreX = { manual -> actions.bridge?.pumpHomeMore(manual, if (manual) 10 else 14, if (manual) 9 else 6) },
        actions = actions,
    )
}

@Composable
internal fun FeedSkeleton(top: Dp) {
    var delayed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(140); delayed = true }
    if (!delayed) return
    Column(Modifier.padding(top = top + Space.xl, start = 16.dp, end = 16.dp)) {
        repeat(3) {
            for (width in listOf(0.45f, 0.95f, 0.8f)) {
                Spacer(Modifier.height(10.dp).fillMaxWidth(width)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(5.dp)))
                Spacer(Modifier.height(12.dp))
            }
            Spacer(Modifier.height(40.dp))
        }
    }
}
