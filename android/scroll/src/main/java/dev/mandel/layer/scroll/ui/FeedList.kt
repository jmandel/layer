package dev.mandel.layer.scroll.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.scroll.FeedGap
import dev.mandel.layer.scroll.ReadingAnchor
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.model.ThreadIndex
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FeedList(
    selectedKey: String?,
    listState: LazyListState,
    posts: List<Post>,
    threads: ThreadIndex,
    savedKeys: Set<String>,
    caughtUpMs: Long,
    loaded: Boolean,
    tabKey: String,
    gapsByAfterPostId: Map<String, List<FeedGap>>,
    fillingGapIds: Set<String>,
    onFillGap: (FeedGap) -> Unit,
    restorePending: Boolean,
    restoreAnchor: () -> ReadingAnchor?,
    onAnchorRestored: (tabKey: String) -> Unit,
    onRecordReadingPosition: (tabKey: String, topPostId: String, offsetPx: Int, topPostAtMs: Long) -> Unit,
    initialLoading: Boolean,
    hasAnyAccount: Boolean,
    xDrift: Boolean,
    cachedMore: Boolean,
    canLoadMoreBsky: Boolean,
    canLoadMoreX: Boolean,
    loadingMore: Boolean,
    images: ImageCache,
    gutter: Dp,
    topPadding: Dp,
    bottomPadding: Dp,
    nowMs: Long,
    onOpenXBanner: () -> Unit,
    onConnectBluesky: () -> Unit,
    onSignInX: () -> Unit,
    onLoadMoreBluesky: () -> Unit,
    onLoadMoreX: (manual: Boolean) -> Unit,
    actions: PostActions,
) {
    if (posts.isEmpty()) {
        if (!loaded) {
            FeedSkeleton(topPadding)
            return
        }
        if (initialLoading) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(strokeWidth = 3.dp)
            }
            return
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.xxl, vertical = Space.xxl),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = if (hasAnyAccount) "No posts here yet" else "Your feed",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(Space.sm))
            Text(
                text = if (hasAnyAccount) {
                    "Pull down to refresh or choose another source."
                } else {
                    "Connect Bluesky or X to read posts in chronological order."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            if (!hasAnyAccount) {
                Spacer(Modifier.height(Space.xl))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Space.md, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(Space.sm),
                ) {
                    Button(onClick = onConnectBluesky, modifier = Modifier.heightIn(min = TouchMin)) {
                        Text("Connect Bluesky")
                    }
                    FilledTonalButton(onClick = onSignInX, modifier = Modifier.heightIn(min = TouchMin)) {
                        Text("Sign in to X")
                    }
                }
            }
        }
        return
    }

    // Hold incoming batch updates while user is actively flinging so scroll never stutters or jumps.
    var displayedPosts by remember { mutableStateOf(posts) }
    LaunchedEffect(posts) {
        if (displayedPosts.isEmpty() || !listState.isScrollInProgress) {
            displayedPosts = posts
        }
    }
    LaunchedEffect(listState, posts) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (!scrolling && displayedPosts !== posts) {
                displayedPosts = posts
            }
        }
    }

    var lastAttempt by remember { mutableStateOf<String?>(null) }
    val latestLoadMoreBluesky by rememberUpdatedState(onLoadMoreBluesky)
    val latestLoadMoreX by rememberUpdatedState(onLoadMoreX)
    // Proactive read-ahead for both Bluesky and X: stay ~25 posts ahead of the user's viewport
    // and re-check whenever a prior fetch settles while still near the bottom.
    LaunchedEffect(listState, cachedMore, canLoadMoreBsky, canLoadMoreX, loadingMore, displayedPosts.size) {
        snapshotFlow {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            lastVisible to listState.layoutInfo.totalItemsCount
        }.collect { (lastVisible, total) ->
            val tail = displayedPosts.lastOrNull()?.postKey
            if (total > 0 && lastVisible >= total - 25 && !loadingMore && !cachedMore && lastAttempt != tail) {
                if (canLoadMoreBsky || canLoadMoreX) lastAttempt = tail
                if (canLoadMoreBsky) latestLoadMoreBluesky()
                if (canLoadMoreX) latestLoadMoreX(false)
            }
        }
    }

    // Gaps and the read marker belong to their post, so there is one stable row per post.
    val banner = if (xDrift) 1 else 0

    // R3 restore: once per tab, after the cold-start paint, put the user back on their saved anchor. If they
    // already started scrolling, their gesture wins and we never jump (§3).
    LaunchedEffect(listState, tabKey, restorePending, displayedPosts.size, cachedMore) {
        if (!restorePending || displayedPosts.isEmpty()) return@LaunchedEffect
        val anchor = restoreAnchor()
        val untouched = !listState.isScrollInProgress &&
            listState.firstVisibleItemIndex == 0 &&
            listState.firstVisibleItemScrollOffset == 0
        if (anchor != null && untouched) {
            val exact = displayedPosts.indexOfFirst { it.postKey == threads.anchor(anchor.topPostId) }
                .takeIf { it >= 0 }?.plus(banner)
            if (exact == null && cachedMore) return@LaunchedEffect
            val target = exact
                // Anchor post aged out of the cache: land on the newest post the user had already read.
                ?: displayedPosts.indexOfFirst { it.sortAtMs <= anchor.caughtUpMs }.takeIf { it >= 0 }?.plus(banner)
            if (target != null && (target > 0 || (exact != null && anchor.offsetPx > 0))) {
                listState.scrollToItem(target, if (exact != null && threads.anchor(anchor.topPostId) == anchor.topPostId) anchor.offsetPx.coerceAtLeast(0) else 0)
            }
        }
        onAnchorRestored(tabKey)
    }

    // R3 record: when a user-driven scroll settles, persist the first visible *post* (never the banner/gap rows)
    // so position survives process death and "Caught up" advances only as far as the user actually read.
    val latestPosts by rememberUpdatedState(displayedPosts)
    val latestBanner by rememberUpdatedState(banner)
    val latestRecord by rememberUpdatedState(onRecordReadingPosition)
    val latestRestorePending by rememberUpdatedState(restorePending)
    var unsavedScroll by remember(listState) { mutableStateOf(false) }
    val recordNow: () -> Unit = remember(listState, tabKey) {
        {
            val firstIdx = listState.firstVisibleItemIndex
            val top = listState.layoutInfo.visibleItemsInfo.firstNotNullOfOrNull { info ->
                latestPosts.getOrNull(info.index - latestBanner)?.takeIf { it.postKey == info.key }?.let { info to it }
            }
            if (top != null && !latestRestorePending) {
                val (info, post) = top
                val offset = if (info.index == firstIdx) listState.firstVisibleItemScrollOffset else 0
                latestRecord(tabKey, post.postKey, offset, post.sortAtMs)
                unsavedScroll = false
            }
        }
    }
    LaunchedEffect(listState, recordNow) {
        snapshotFlow { listState.isScrollInProgress }.collectLatest { scrolling ->
            if (scrolling) {
                unsavedScroll = true
            } else if (unsavedScroll) {
                delay(400L)
                recordNow()
            }
        }
    }
    // Flush immediately if Scroll is backgrounded or swiped away mid-debounce.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, recordNow) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && unsavedScroll) recordNow()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (unsavedScroll) recordNow()
        }
    }

    // The "Caught up" divider is a snapshot: it moves only when newer posts arrive at the head (refresh), never
    // while the user reads, so recording progress can't insert/move a divider under their thumb (§3).
    val headKey = displayedPosts.firstOrNull()?.postKey
    val dividerSnapshotMs = remember(listState, headKey) { caughtUpMs }
    val dividerMs = if (dividerSnapshotMs > 0L) dividerSnapshotMs else caughtUpMs
    val caughtUpIndex = remember(displayedPosts, dividerMs) {
        if (dividerMs <= 0L) -1
        else {
            val idx = displayedPosts.indexOfFirst { it.sortAtMs <= dividerMs }
            if (idx > 0) idx else -1
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = topPadding, bottom = bottomPadding),
    ) {
        if (xDrift) {
            item(key = "x_drift_banner") {
                QuietBanner(
                    text = "X's page layout shifted — open X directly to keep reading.",
                    actionLabel = "Open X",
                    gutter = gutter,
                    onAction = onOpenXBanner,
                )
            }
        }
        itemsIndexed(displayedPosts, key = { _, post -> post.postKey }, contentType = { _, _ -> "post" }) { index, post ->
            if (index == caughtUpIndex) CaughtUpDivider(gutter)
            PostRow(
                post = post,
                selected = post.postKey == selectedKey,
                threadCount = threads.count(post.postKey),
                saved = post.postKey in savedKeys,
                images = images,
                gutter = gutter,
                nowMs = nowMs,
                actions = actions,
            )
            gapsByAfterPostId[post.postKey]?.forEach { gap ->
                GapRow(
                    filling = gap.afterPostId in fillingGapIds,
                    gutter = gutter,
                    onClick = { onFillGap(gap) },
                )
            }
        }
        if (canLoadMoreBsky || canLoadMoreX) {
            item(key = "load_more") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = Space.lg),
                    contentAlignment = Alignment.Center,
                ) {
                    if (loadingMore) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Space.sm),
                            modifier = Modifier.heightIn(min = TouchMin),
                        ) {
                            CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                            Text(
                                text = "Loading older…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        OutlinedButton(
                            onClick = {
                                if (canLoadMoreBsky) onLoadMoreBluesky()
                                if (canLoadMoreX) onLoadMoreX(true)
                            },
                            modifier = Modifier.heightIn(min = TouchMin),
                        ) {
                            Text("Load older")
                        }
                    }
                }
            }
        }
    }
}
