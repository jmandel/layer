package dev.mandel.layer.reed.ui

import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import dev.mandel.layer.design.BusyLine
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerTheme
import dev.mandel.layer.design.LayerTopBar
import dev.mandel.layer.design.PillSearch
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.SectionTitle
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.design.TwoPaneMin
import dev.mandel.layer.design.screenGutter
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.mandel.layer.reed.FeedGap
import dev.mandel.layer.reed.ReadingAnchor
import dev.mandel.layer.reed.ReedController
import dev.mandel.layer.reed.ai.OcrReflow
import dev.mandel.layer.reed.model.Author
import dev.mandel.layer.reed.model.FeedFilter
import dev.mandel.layer.reed.model.ImageInsight
import dev.mandel.layer.reed.model.Network
import dev.mandel.layer.reed.model.Post
import dev.mandel.layer.reed.model.ProfileState
import dev.mandel.layer.reed.model.ReedTab
import dev.mandel.layer.reed.model.ThreadState
import dev.mandel.layer.reed.model.XBridgeState
import dev.mandel.layer.reed.net.SessionStore
import dev.mandel.layer.reed.net.XWebViewBridge
import dev.mandel.layer.reed.sync.LayerSyncMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.BreakIterator

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReedAppUi(
    controller: ReedController,
    images: ImageCache,
    xBridge: XWebViewBridge,
    xOverlayOpen: Boolean,
    xOverlayTitle: String,
    layerMode: LayerSyncMode,
    onShowXOverlay: (title: String) -> Unit,
    onHideXOverlay: () -> Unit,
    onRefreshAll: () -> Unit,
    onLoadMoreX: (manual: Boolean) -> Unit,
    onLoadMoreXRoute: () -> Unit,
    onOpenXSignIn: () -> Unit,
    onOpenInX: (Post) -> Unit,
    onOpenXProfileOverlay: (String) -> Unit,
    onOpenPost: (Post) -> Unit,
    onCloseThread: () -> Unit,
    onOpenAuthor: (Author) -> Unit,
    onCloseProfile: () -> Unit,
    onOpenMention: (Network, String) -> Unit,
    onSignOutX: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onShare: (Post) -> Unit,
) {
    LayerTheme {
        val scheme = MaterialTheme.colorScheme
        val posts by controller.posts.collectAsState()
        val saved by controller.saved.collectAsState()
        val savedKeys by controller.savedKeys.collectAsState()
        val caughtUpMs by controller.caughtUpMs.collectAsState()
        val loaded by controller.loaded.collectAsState()
        val bskySession by controller.bskySession.collectAsState()
        val bskyRefreshing by controller.bskyRefreshing.collectAsState()
        val bskyLoadingMore by controller.bskyLoadingMore.collectAsState()
        val bskyCursor by controller.bskyCursor.collectAsState()
        val xState by controller.xState.collectAsState()
        val xLoadingMore by controller.xLoadingMore.collectAsState()
        val xDrift by controller.xDriftWarning.collectAsState()
        val thread by controller.thread.collectAsState()
        val profile by controller.profile.collectAsState()
        val statusMsg by controller.statusMessage.collectAsState()
        val imageInsights by controller.imageInsights.collectAsState()
        val ocrInFlight by controller.ocrInFlight.collectAsState()
        val ocrErrors by controller.ocrErrors.collectAsState()
        val aiStates by controller.aiDescribeStates.collectAsState()
        val layerAiCaps by controller.layerAiCaps.collectAsState()
        val selectedAiProfileId by controller.selectedAiProfileId.collectAsState()
        val readerFontStep by controller.readerFontStep.collectAsState()
        val feedGaps by controller.feedGaps.collectAsState()
        val fillingGapIds by controller.fillingGapIds.collectAsState()
        val readingAnchors by controller.savedReadingAnchors.collectAsState()

        var tab by rememberSaveable { mutableStateOf(ReedTab.FEED) }
        var filter by rememberSaveable { mutableStateOf(FeedFilter.ALL) }
        SideEffect {
            controller.debugTab = tab.label
            controller.debugFilter = filter.label
        }
        var savedQuery by rememberSaveable { mutableStateOf("") }
        var accountsOpen by rememberSaveable { mutableStateOf(false) }
        var replyTarget by remember { mutableStateOf<Post?>(null) }
        var mediaViewer by remember { mutableStateOf<MediaViewerTarget?>(null) }
        var pulledRefresh by remember { mutableStateOf(false) }

        // Hoist per-filter list states so filter/tab switches and Fold/Unfold preserve exact reading position.
        val uiScope = rememberCoroutineScope()
        val feedAllState = rememberLazyListState()
        val feedBskyState = rememberLazyListState()
        val feedXState = rememberLazyListState()
        val feedListState = when (filter) {
            FeedFilter.ALL -> feedAllState
            FeedFilter.BLUESKY -> feedBskyState
            FeedFilter.X -> feedXState
        }
        // R3: each filter tab restores its saved reading anchor exactly once per UI lifetime (cold start), and never
        // again while the user browses or refreshes (§3). Saveable so Fold/rotation don't re-jump either.
        var restoredFeedTabs by rememberSaveable { mutableStateOf("") }
        val savedListState = rememberLazyListState()
        val threadListState = remember(thread?.focusKey) { LazyListState() }
        val profileListState = remember(profile?.actorKey) { LazyListState() }

        val context = LocalContext.current
        val accessibility = remember(context) { context.getSystemService(AccessibilityManager::class.java) }
        var touchExploration by remember(accessibility) { mutableStateOf(accessibility?.isTouchExplorationEnabled == true) }
        DisposableEffect(accessibility) {
            val listener = AccessibilityManager.TouchExplorationStateChangeListener { touchExploration = it }
            accessibility?.addTouchExplorationStateChangeListener(listener)
            onDispose { accessibility?.removeTouchExplorationStateChangeListener(listener) }
        }
        val barHeightDp = 56.dp
        val barHeightPx = with(LocalDensity.current) { barHeightDp.toPx() }
        val chrome = remember(barHeightPx) { CollapsingChrome(barHeightPx) }
        chrome.pinned = touchExploration

        val activeListState = if (tab == ReedTab.FEED) feedListState else savedListState
        val navBottomPad = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        BackHandler(
            enabled = tab == ReedTab.SAVED &&
                mediaViewer == null &&
                !xOverlayOpen &&
                profile == null &&
                thread == null,
        ) {
            tab = ReedTab.FEED
            chrome.show()
        }
        LaunchedEffect(tab, filter) {
            chrome.show()
        }
        LaunchedEffect(activeListState, barHeightPx) {
            snapshotFlow { activeListState.isScrollInProgress }
                .filter { !it }
                .collect {
                    val atTop = activeListState.firstVisibleItemIndex == 0 &&
                        activeListState.firstVisibleItemScrollOffset < barHeightPx
                    chrome.settle(atTop)
                }
        }

        val onOpenMedia: (Post, Int, Boolean) -> Unit = remember {
            { post, idx, startInReader ->
                mediaViewer = MediaViewerTarget(post = post, startIndex = idx, startInReader = startInReader)
            }
        }

        var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(Unit) {
            while (true) {
                delay(30_000L)
                nowMs = System.currentTimeMillis()
            }
        }

        val snackbar = remember { SnackbarHostState() }
        LaunchedEffect(statusMsg) {
            val msg = statusMsg ?: return@LaunchedEffect
            snackbar.showSnackbar(msg)
            controller.consumeStatus()
        }

        val visiblePosts = remember(posts, filter) {
            when (filter) {
                FeedFilter.ALL -> posts
                FeedFilter.BLUESKY -> posts.filter { it.network == Network.BLUESKY }
                FeedFilter.X -> posts.filter { it.network == Network.X }
            }
        }
        var visibleSaved by remember { mutableStateOf(saved) }
        var savedSnippets by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
        LaunchedEffect(saved, savedQuery, imageInsights) {
            val q = savedQuery.trim()
            if (q.isEmpty()) {
                visibleSaved = saved
                savedSnippets = emptyMap()
            } else {
                val (filtered, snippets) = withContext(Dispatchers.Default) {
                    val out = ArrayList<Post>()
                    val snips = HashMap<String, String>()
                    for (p in saved) {
                        if (OcrReflow.matchesSavedQuery(p, q, imageInsights)) {
                            out += p
                            extractImageOnlySnippet(p, q, imageInsights)?.let { snips[p.postKey] = it }
                        }
                    }
                    out to snips
                }
                visibleSaved = filtered
                savedSnippets = snippets
            }
        }

        // R2: only show gaps this filter can display and the controller can actually fill (Bluesky, signed in).
        val visibleGaps = remember(feedGaps, filter, bskySession != null) {
            if (bskySession == null || filter == FeedFilter.X) {
                emptyMap()
            } else {
                feedGaps
                    .filter { it.source == Network.BLUESKY && it.cursor.isNotBlank() }
                    .associateBy { it.afterPostId }
            }
        }
        val feedTabKey = filter.name
        val feedAnchor = readingAnchors[feedTabKey]
        // "Caught up" reflects what was read in this tab; fall back to the global (Layer-synced) mark.
        val feedCaughtUpMs = feedAnchor?.caughtUpMs?.takeIf { it > 0L } ?: caughtUpMs
        val restorePending = loaded && feedTabKey !in restoredFeedTabs.split(',')

        val isInitialEmptyLoading = tab == ReedTab.FEED && visiblePosts.isEmpty() &&
            (bskyRefreshing || (!xOverlayOpen && xState == XBridgeState.SYNCING))
        val isSyncActive = bskyRefreshing || (!xOverlayOpen && xState == XBridgeState.SYNCING)
        LaunchedEffect(isSyncActive, pulledRefresh) {
            if (!isSyncActive && pulledRefresh) {
                delay(250L)
                if (!bskyRefreshing && (xOverlayOpen || xState != XBridgeState.SYNCING)) {
                    pulledRefresh = false
                }
            }
        }
        // One Indicator Per Fact (§8): omit load-more (button shows its own state), omit X sync
        // while the X overlay shows its own hairline, omit while pull-to-refresh or centered spinner is active.
        val isFeedBusy = !isInitialEmptyLoading && !pulledRefresh && isSyncActive

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(scheme.surface),
        ) {
            val twoPane = maxWidth >= TwoPaneMin
            // Calculate pane gutter from pane width: 16dp inside each 336dp unfolded half-pane (like Pods).
            val paneGutter = if (twoPane) Space.lg else screenGutter(maxWidth)

            // Persistent single WebView host. Always attached at non-zero layout size so
            // X's virtualized DOM stays alive; z-index flips in 0ms when user enters X mode.
            val webHostModifier = when {
                !xOverlayOpen -> Modifier
                    .fillMaxSize()
                    .zIndex(0f)
                twoPane -> Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(0.5f)
                    .align(Alignment.CenterEnd)
                    .zIndex(2f)
                else -> Modifier
                    .fillMaxSize()
                    .zIndex(2f)
            }
            Surface(
                color = scheme.surface,
                contentColor = scheme.onSurface,
                modifier = webHostModifier,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .imePadding(),
                ) {
                    if (xOverlayOpen) {
                        LayerTopBar(
                            title = xOverlayTitle,
                            gutter = paneGutter,
                            leadingIcon = ReedIcons.Back,
                            leadingDescription = "Return to Reed",
                            onLeadingClick = onHideXOverlay,
                            trailing = {
                                LayerIconButton(
                                    icon = ReedIcons.Refresh,
                                    description = "Reload X",
                                    onClick = { xBridge.reloadActive() },
                                )
                            },
                        )
                        BusyLine(busy = xState == XBridgeState.SYNCING)
                    }
                    AndroidView(
                        factory = { xBridge.hostView },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                }
            }

            // Main Compose surface layered above the background WebView.
            Surface(
                color = scheme.surface,
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(1f),
            ) {
                Row(Modifier.fillMaxSize()) {
                    // Left / primary column (50% on unfolded Fold, 100% on cover screen)
                    Column(
                        modifier = Modifier
                            .then(if (twoPane) Modifier.weight(1f) else Modifier.fillMaxSize())
                            .statusBarsPadding(),
                    ) {
                        val bskyConnected = bskySession != null
                        val xConnected = xState == XBridgeState.READY || xState == XBridgeState.SYNCING
                        val pullState = rememberPullToRefreshState()

                        val tapTopOrRefresh: () -> Unit = {
                            chrome.show()
                            val atTop = activeListState.firstVisibleItemIndex == 0 &&
                                activeListState.firstVisibleItemScrollOffset == 0
                            if (tab == ReedTab.FEED && atTop) {
                                onRefreshAll()
                            } else {
                                uiScope.launch { activeListState.scrollToItem(0) }
                            }
                        }

                        // Condensed 56dp chrome overlaid on the list: collapses 1:1 while scrolling down
                        // and peeks back immediately on scroll up, leaving 100% of screen height for reading.
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .clipToBounds()
                                .nestedScroll(chrome.connection),
                        ) {
                            when (tab) {
                                ReedTab.FEED -> PullToRefreshBox(
                                    isRefreshing = pulledRefresh && isSyncActive,
                                    state = pullState,
                                    onRefresh = {
                                        pulledRefresh = true
                                        onRefreshAll()
                                    },
                                    indicator = {
                                        PullToRefreshDefaults.Indicator(
                                            state = pullState,
                                            isRefreshing = pulledRefresh && isSyncActive,
                                            modifier = Modifier
                                                .align(Alignment.TopCenter)
                                                .padding(top = barHeightDp),
                                        )
                                    },
                                    modifier = Modifier.fillMaxSize(),
                                ) {
                                    FeedList(
                                        listState = feedListState,
                                        posts = visiblePosts,
                                        savedKeys = savedKeys,
                                        caughtUpMs = feedCaughtUpMs,
                                        loaded = loaded,
                                        tabKey = feedTabKey,
                                        gapsByAfterPostId = visibleGaps,
                                        fillingGapIds = fillingGapIds,
                                        onFillGap = { controller.fillGap(it) },
                                        restorePending = restorePending,
                                        // Read straight from the flow: hydration publishes anchors before `loaded`.
                                        restoreAnchor = { controller.savedReadingAnchors.value[feedTabKey] },
                                        onAnchorRestored = { key ->
                                            if (key !in restoredFeedTabs.split(',')) {
                                                restoredFeedTabs = if (restoredFeedTabs.isEmpty()) key else "$restoredFeedTabs,$key"
                                            }
                                        },
                                        onRecordReadingPosition = { key, postId, offsetPx, atMs ->
                                            controller.recordReadingPosition(key, postId, offsetPx, atMs)
                                        },
                                        initialLoading = isInitialEmptyLoading,
                                        hasAnyAccount = bskyConnected || xConnected,
                                        xDrift = xDrift,
                                        canLoadMoreBsky = filter != FeedFilter.X && bskySession != null && bskyCursor != null,
                                        canLoadMoreX = filter != FeedFilter.BLUESKY && xConnected,
                                        loadingMore = (filter != FeedFilter.X && bskyLoadingMore) ||
                                            (filter != FeedFilter.BLUESKY && xLoadingMore),
                                        images = images,
                                        gutter = paneGutter,
                                        topPadding = barHeightDp,
                                        bottomPadding = navBottomPad + Space.xl,
                                        nowMs = nowMs,
                                        onOpenXBanner = { onShowXOverlay("X") },
                                        onConnectBluesky = { accountsOpen = true },
                                        onSignInX = onOpenXSignIn,
                                        onLoadMoreBluesky = { controller.loadMoreBluesky() },
                                        onLoadMoreX = onLoadMoreX,
                                        onOpenPost = onOpenPost,
                                        onOpenAuthor = onOpenAuthor,
                                        onOpenMention = onOpenMention,
                                        onOpenUrl = onOpenUrl,
                                        onOpenMedia = onOpenMedia,
                                        onReply = { replyTarget = it },
                                        onToggleRepost = { controller.toggleRepost(it) },
                                        onToggleLike = { controller.toggleLike(it) },
                                        onToggleSaved = { controller.toggleSaved(it) },
                                        onShare = onShare,
                                        onOpenInX = onOpenInX,
                                    )
                                }

                                ReedTab.SAVED -> SavedList(
                                    listState = savedListState,
                                    posts = visibleSaved,
                                    savedKeys = savedKeys,
                                    snippets = savedSnippets,
                                    query = savedQuery,
                                    images = images,
                                    gutter = paneGutter,
                                    topPadding = 64.dp,
                                    bottomPadding = navBottomPad + Space.xl,
                                    nowMs = nowMs,
                                    onOpenPost = onOpenPost,
                                    onOpenAuthor = onOpenAuthor,
                                    onOpenMention = onOpenMention,
                                    onOpenUrl = onOpenUrl,
                                    onOpenMedia = onOpenMedia,
                                    onReply = { replyTarget = it },
                                    onToggleRepost = { controller.toggleRepost(it) },
                                    onToggleLike = { controller.toggleLike(it) },
                                    onToggleSaved = { controller.toggleSaved(it) },
                                    onShare = onShare,
                                    onOpenInX = onOpenInX,
                                )
                            }

                            // Overlaid 56dp single-row bar (draw-phase translationY only: zero relayout/recomposition).
                            // Saved lives right in the bar so there is zero bottom bar taking up reading height.
                            if (tab == ReedTab.FEED) {
                                FeedChromeBar(
                                    filter = filter,
                                    savedCount = saved.size,
                                    gutter = paneGutter,
                                    onSelectFilter = { next ->
                                        if (next == filter) {
                                            tapTopOrRefresh()
                                        } else {
                                            filter = next
                                            chrome.show()
                                        }
                                    },
                                    onTapTitle = tapTopOrRefresh,
                                    onRefresh = onRefreshAll,
                                    onOpenSaved = {
                                        tab = ReedTab.SAVED
                                        chrome.show()
                                    },
                                    onOpenAccounts = { accountsOpen = true },
                                    modifier = Modifier
                                        .align(Alignment.TopCenter)
                                        .graphicsLayer { translationY = chrome.offsetPx },
                                )
                            } else {
                                SavedChromeBar(
                                    query = savedQuery,
                                    totalSaved = saved.size,
                                    gutter = paneGutter,
                                    onBack = {
                                        tab = ReedTab.FEED
                                        chrome.show()
                                    },
                                    onQueryChange = { savedQuery = it },
                                    onOpenAccounts = { accountsOpen = true },
                                    modifier = Modifier
                                        .align(Alignment.TopCenter)
                                        .graphicsLayer { translationY = chrome.offsetPx },
                                )
                            }

                            // Progress hairline rides the bar's bottom edge and pins to top when bar hides.
                            BusyLine(
                                busy = isFeedBusy,
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .graphicsLayer {
                                        translationY = (chrome.offsetPx + barHeightPx).coerceAtLeast(0f)
                                    },
                            )
                        }
                    }

                    // Right-hand 50% detail pane on unfolded Fold (>=664dp)
                    if (twoPane) {
                        VerticalDivider(thickness = 1.dp, color = scheme.outlineVariant)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .statusBarsPadding()
                                .navigationBarsPadding(),
                        ) {
                            val p = profile
                            val t = thread
                            when {
                                p != null -> ProfilePane(
                                    listState = profileListState,
                                    state = p,
                                    savedKeys = savedKeys,
                                    images = images,
                                    gutter = paneGutter,
                                    nowMs = nowMs,
                                    showBack = t != null,
                                    onBack = onCloseProfile,
                                    onToggleFollow = {
                                        if (p.profile.network == Network.BLUESKY) controller.toggleFollow()
                                        else onOpenXProfileOverlay(p.profile.handle)
                                    },
                                    onOpenInXProfile = { onOpenXProfileOverlay(p.profile.handle) },
                                    onLoadMore = { controller.loadMoreProfilePosts(onLoadMoreXRoute) },
                                    onOpenPost = onOpenPost,
                                    onOpenAuthor = onOpenAuthor,
                                    onOpenMention = onOpenMention,
                                    onOpenUrl = onOpenUrl,
                                    onOpenMedia = onOpenMedia,
                                    onReply = { replyTarget = it },
                                    onToggleRepost = { controller.toggleRepost(it) },
                                    onToggleLike = { controller.toggleLike(it) },
                                    onToggleSaved = { controller.toggleSaved(it) },
                                    onShare = onShare,
                                    onOpenInX = onOpenInX,
                                )
                                t != null -> ThreadPane(
                                    listState = threadListState,
                                    state = t,
                                    savedKeys = savedKeys,
                                    images = images,
                                    gutter = paneGutter,
                                    nowMs = nowMs,
                                    showBack = false,
                                    onBack = onCloseThread,
                                    onLoadMoreX = onLoadMoreXRoute,
                                    onOpenPost = onOpenPost,
                                    onOpenAuthor = onOpenAuthor,
                                    onOpenMention = onOpenMention,
                                    onOpenUrl = onOpenUrl,
                                    onOpenMedia = onOpenMedia,
                                    onReply = { replyTarget = it },
                                    onToggleRepost = { controller.toggleRepost(it) },
                                    onToggleLike = { controller.toggleLike(it) },
                                    onToggleSaved = { controller.toggleSaved(it) },
                                    onShare = onShare,
                                    onOpenInX = onOpenInX,
                                )
                                else -> EmptyDetailPane(
                                    xConnected = xState == XBridgeState.READY || xState == XBridgeState.SYNCING,
                                    onOpenX = { onShowXOverlay("X") },
                                )
                            }
                        }
                    }
                }
            }

            // Compact-screen full-screen Thread overlay (0ms instant switch)
            val currentThread = thread
            val currentProfile = profile
            if (!twoPane && currentThread != null && currentProfile == null && !xOverlayOpen) {
                Surface(
                    color = scheme.surface,
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(2f)
                        .statusBarsPadding()
                        .navigationBarsPadding(),
                ) {
                    ThreadPane(
                        listState = threadListState,
                        state = currentThread,
                        savedKeys = savedKeys,
                        images = images,
                        gutter = paneGutter,
                        nowMs = nowMs,
                        showBack = true,
                        onBack = onCloseThread,
                        onLoadMoreX = onLoadMoreXRoute,
                        onOpenPost = onOpenPost,
                        onOpenAuthor = onOpenAuthor,
                        onOpenMention = onOpenMention,
                        onOpenUrl = onOpenUrl,
                        onOpenMedia = onOpenMedia,
                        onReply = { replyTarget = it },
                        onToggleRepost = { controller.toggleRepost(it) },
                        onToggleLike = { controller.toggleLike(it) },
                        onToggleSaved = { controller.toggleSaved(it) },
                        onShare = onShare,
                        onOpenInX = onOpenInX,
                    )
                }
            }

            // Compact-screen full-screen Profile overlay (0ms instant switch, sits above Thread)
            if (!twoPane && currentProfile != null && !xOverlayOpen) {
                Surface(
                    color = scheme.surface,
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(2.5f)
                        .statusBarsPadding()
                        .navigationBarsPadding(),
                ) {
                    ProfilePane(
                        listState = profileListState,
                        state = currentProfile,
                        savedKeys = savedKeys,
                        images = images,
                        gutter = paneGutter,
                        nowMs = nowMs,
                        showBack = true,
                        onBack = onCloseProfile,
                        onToggleFollow = {
                            if (currentProfile.profile.network == Network.BLUESKY) controller.toggleFollow()
                            else onOpenXProfileOverlay(currentProfile.profile.handle)
                        },
                        onOpenInXProfile = { onOpenXProfileOverlay(currentProfile.profile.handle) },
                        onLoadMore = { controller.loadMoreProfilePosts(onLoadMoreXRoute) },
                        onOpenPost = onOpenPost,
                        onOpenAuthor = onOpenAuthor,
                        onOpenMention = onOpenMention,
                        onOpenUrl = onOpenUrl,
                        onOpenMedia = onOpenMedia,
                        onReply = { replyTarget = it },
                        onToggleRepost = { controller.toggleRepost(it) },
                        onToggleLike = { controller.toggleLike(it) },
                        onToggleSaved = { controller.toggleSaved(it) },
                        onShare = onShare,
                        onOpenInX = onOpenInX,
                    )
                }
            }

            // Full-window opaque Media Viewer + Pinch-Zoom + Dual-Engine Reader Mode (0ms flip).
            val activeViewer = mediaViewer
            if (activeViewer != null) {
                MediaViewerOverlay(
                    target = activeViewer,
                    images = images,
                    insights = imageInsights,
                    ocrInFlight = ocrInFlight,
                    ocrErrors = ocrErrors,
                    aiStates = aiStates,
                    layerAiCaps = layerAiCaps,
                    selectedAiProfileId = selectedAiProfileId,
                    fontStep = readerFontStep,
                    onRefreshLayerCaps = { controller.refreshLayerAiCapabilities() },
                    onRequestOcr = { urls, force -> controller.requestOcr(urls, force) },
                    onRequestAi = { url, postCtx, allowDownload, force, profileId ->
                        controller.requestAiDescription(url, postCtx, allowDownload, force, profileId)
                    },
                    onSelectAiProfile = { controller.selectAiProfile(it) },
                    onCancelAi = { url -> controller.cancelAiDescription(url) },
                    onCycleFontStep = { controller.cycleReaderFontStep() },
                    onShowMessage = { msg -> uiScope.launch { snackbar.showSnackbar(msg) } },
                    onDismiss = { mediaViewer = null },
                    modifier = Modifier.zIndex(4f),
                )
            }

            SnackbarHost(
                hostState = snackbar,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = Space.lg)
                    .zIndex(5f),
            )
        }

        if (accountsOpen) {
            AccountsSheet(
                bskyHandle = bskySession?.handle,
                bskyPds = bskySession?.pds,
                xState = xState,
                layerMode = layerMode,
                onDismiss = { accountsOpen = false },
                onLoginBluesky = { id, pw, pds, cb ->
                    controller.loginBluesky(id, pw, pds, cb)
                },
                onLogoutBluesky = { controller.logoutBluesky() },
                onOpenXSignIn = {
                    accountsOpen = false
                    onOpenXSignIn()
                },
                onBrowseX = {
                    accountsOpen = false
                    onShowXOverlay("X")
                },
                onSignOutX = onSignOutX,
            )
        }

        val target = replyTarget
        if (target != null) {
            ReplySheet(
                parent = target,
                onDismiss = { replyTarget = null },
                onSend = { text, cb ->
                    controller.sendReply(target, text, cb)
                },
            )
        }
    }
}

@Stable
private class CollapsingChrome(private val heightPx: Float) {
    var offsetPx by mutableFloatStateOf(0f)
    var pinned by mutableStateOf(false)

    val connection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (!pinned && heightPx > 0f) {
                offsetPx = (offsetPx + available.y).coerceIn(-heightPx, 0f)
            }
            return Offset.Zero
        }
    }

    suspend fun settle(atTop: Boolean) {
        if (pinned || heightPx <= 0f) {
            offsetPx = 0f
            return
        }
        val target = if (atTop || offsetPx > -heightPx / 2f) 0f else -heightPx
        if (offsetPx != target) {
            animate(offsetPx, target, animationSpec = tween(160)) { v, _ -> offsetPx = v }
        }
    }

    fun show() {
        offsetPx = 0f
    }
}

@Composable
private fun FeedChromeBar(
    filter: FeedFilter,
    savedCount: Int,
    gutter: Dp,
    onSelectFilter: (FeedFilter) -> Unit,
    onTapTitle: () -> Unit,
    onRefresh: () -> Unit,
    onOpenSaved: () -> Unit,
    onOpenAccounts: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val endPad = (gutter - 12.dp).coerceAtLeast(4.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(56.dp)
            .background(scheme.surface)
            .padding(start = gutter, end = endPad),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = TouchMin)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onTapTitle,
                )
                .semantics {
                    heading()
                    customActions = listOf(
                        CustomAccessibilityAction("Refresh feed") {
                            onRefresh()
                            true
                        },
                    )
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                text = "Reed",
                style = MaterialTheme.typography.titleLarge,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        SourceSwitch(
            selected = filter,
            onSelect = onSelectFilter,
        )
        Spacer(Modifier.width(Space.xs))
        LayerIconButton(
            icon = ReedIcons.Bookmark,
            description = if (savedCount > 0) "Saved ($savedCount)" else "Saved",
            onClick = onOpenSaved,
        )
        LayerIconButton(
            icon = ReedIcons.Account,
            description = "Accounts",
            onClick = onOpenAccounts,
        )
    }
}

@Composable
private fun SourceSwitch(
    selected: FeedFilter,
    onSelect: (FeedFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .height(40.dp)
            .clip(PillShape)
            .background(scheme.surfaceContainerHigh)
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FeedFilter.entries.forEach { option ->
            val isSelected = option == selected
            val desc = when (option) {
                FeedFilter.ALL -> "All sources"
                FeedFilter.BLUESKY -> "Bluesky only"
                FeedFilter.X -> "X only"
            }
            Box(
                modifier = Modifier
                    .height(34.dp)
                    .width(42.dp)
                    .clip(PillShape)
                    .background(if (isSelected) scheme.secondaryContainer else Color.Transparent)
                    .clickable(role = Role.Tab) { onSelect(option) }
                    .semantics { contentDescription = desc },
                contentAlignment = Alignment.Center,
            ) {
                val fg = if (isSelected) scheme.onSecondaryContainer else scheme.onSurfaceVariant
                when (option) {
                    FeedFilter.ALL -> Text(
                        text = "All",
                        style = MaterialTheme.typography.labelMedium,
                        color = fg,
                        maxLines = 1,
                    )
                    FeedFilter.BLUESKY -> ReedIcon(
                        icon = ReedIcons.Bluesky,
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(18.dp),
                    )
                    FeedFilter.X -> ReedIcon(
                        icon = ReedIcons.X,
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SavedChromeBar(
    query: String,
    totalSaved: Int,
    gutter: Dp,
    onBack: () -> Unit,
    onQueryChange: (String) -> Unit,
    onOpenAccounts: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val edgePad = (gutter - 12.dp).coerceAtLeast(4.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .background(scheme.surface)
            .padding(start = edgePad, end = edgePad, top = Space.xs, bottom = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LayerIconButton(
            icon = ReedIcons.Back,
            description = "Back to Feed",
            tint = scheme.onSurface,
            onClick = onBack,
        )
        PillSearch(
            query = query,
            onQueryChange = onQueryChange,
            placeholder = if (totalSaved > 0) "Search $totalSaved saved" else "Search saved",
            modifier = Modifier.weight(1f),
        )
        LayerIconButton(
            icon = ReedIcons.Account,
            description = "Accounts",
            onClick = onOpenAccounts,
        )
    }
}

private fun extractImageOnlySnippet(
    post: Post,
    query: String,
    insights: Map<String, ImageInsight>,
): String? {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return null
    // Only show "In image:" caption when the match did NOT already appear in the post text or author.
    if (post.text.lowercase().contains(q) ||
        post.author.name.lowercase().contains(q) ||
        post.author.handle.lowercase().contains(q) ||
        post.quote?.text?.lowercase()?.contains(q) == true
    ) {
        return null
    }
    for (m in post.media) {
        val candidates = listOfNotNull(insights[m.url]?.ocrText, insights[m.url]?.aiDescription, m.alt)
        for (src in candidates) {
            val idx = src.lowercase().indexOf(q)
            if (idx >= 0) {
                val start = (idx - 28).coerceAtLeast(0)
                val end = (idx + q.length + 52).coerceAtMost(src.length)
                val slice = src.substring(start, end).replace('\n', ' ').trim()
                val prefix = if (start > 0) "…" else ""
                val suffix = if (end < src.length) "…" else ""
                return "$prefix$slice$suffix"
            }
        }
    }
    return null
}

@Composable
private fun QuietBanner(
    text: String,
    actionLabel: String,
    gutter: Dp,
    onAction: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainerLow)
            .padding(horizontal = gutter, vertical = Space.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onAction) {
            Text(actionLabel)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FeedList(
    listState: LazyListState,
    posts: List<Post>,
    savedKeys: Set<String>,
    caughtUpMs: Long,
    loaded: Boolean,
    tabKey: String,
    gapsByAfterPostId: Map<String, FeedGap>,
    fillingGapIds: Set<String>,
    onFillGap: (FeedGap) -> Unit,
    restorePending: Boolean,
    restoreAnchor: () -> ReadingAnchor?,
    onAnchorRestored: (tabKey: String) -> Unit,
    onRecordReadingPosition: (tabKey: String, topPostId: String, offsetPx: Int, topPostAtMs: Long) -> Unit,
    initialLoading: Boolean,
    hasAnyAccount: Boolean,
    xDrift: Boolean,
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
    onOpenPost: (Post) -> Unit,
    onOpenAuthor: (Author) -> Unit,
    onOpenMention: (Network, String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenMedia: (Post, Int, Boolean) -> Unit,
    onReply: (Post) -> Unit,
    onToggleRepost: (Post) -> Unit,
    onToggleLike: (Post) -> Unit,
    onToggleSaved: (Post) -> Unit,
    onShare: (Post) -> Unit,
    onOpenInX: (Post) -> Unit,
) {
    if (posts.isEmpty()) {
        if (!loaded) return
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
                text = if (hasAnyAccount) "No posts here yet" else "Your calm reading room",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(Space.sm))
            Text(
                text = if (hasAnyAccount) {
                    "Pull down to refresh Bluesky or open X to capture your timeline."
                } else {
                    "Read Bluesky and X in one chronological stream. Nothing autoplays, nothing nags."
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

    // Proactive read-ahead for both Bluesky and X: stay ~25 posts ahead of the user's viewport
    // and re-check whenever a prior fetch settles while still near the bottom.
    LaunchedEffect(listState, canLoadMoreBsky, canLoadMoreX, loadingMore, displayedPosts.size) {
        snapshotFlow {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            lastVisible to listState.layoutInfo.totalItemsCount
        }.collect { (lastVisible, total) ->
            if (total > 0 && lastVisible >= total - 25 && !loadingMore) {
                if (canLoadMoreBsky) onLoadMoreBluesky()
                if (canLoadMoreX) onLoadMoreX(false)
            }
        }
    }

    // LazyColumn row index of every post, accounting for the drift banner and interleaved gap rows (R2/R3).
    val rowIndexByPostKey = remember(displayedPosts, gapsByAfterPostId, xDrift) {
        val out = HashMap<String, Int>(displayedPosts.size * 2)
        var row = if (xDrift) 1 else 0
        for (p in displayedPosts) {
            out[p.postKey] = row++
            if (p.postKey in gapsByAfterPostId) row++
        }
        out
    }
    val postsByKey = remember(displayedPosts) { displayedPosts.associateBy { it.postKey } }

    // R3 restore: once per tab, after the cold-start paint, put the user back on their saved anchor. If they
    // already started scrolling, their gesture wins and we never jump (§3).
    LaunchedEffect(listState, tabKey, restorePending, displayedPosts.isNotEmpty()) {
        if (!restorePending || displayedPosts.isEmpty()) return@LaunchedEffect
        val anchor = restoreAnchor()
        val untouched = !listState.isScrollInProgress &&
            listState.firstVisibleItemIndex == 0 &&
            listState.firstVisibleItemScrollOffset == 0
        if (anchor != null && untouched) {
            val exact = rowIndexByPostKey[anchor.topPostId]
            val target = exact
                // Anchor post aged out of the cache: land on the newest post the user had already read.
                ?: displayedPosts.firstOrNull { it.sortAtMs <= anchor.caughtUpMs }?.let { rowIndexByPostKey[it.postKey] }
            if (target != null && (target > 0 || (exact != null && anchor.offsetPx > 0))) {
                listState.scrollToItem(target, if (exact != null) anchor.offsetPx.coerceAtLeast(0) else 0)
            }
        }
        onAnchorRestored(tabKey)
    }

    // R3 record: when a user-driven scroll settles, persist the first visible *post* (never the banner/gap rows)
    // so position survives process death and "Caught up" advances only as far as the user actually read.
    val latestPostsByKey by rememberUpdatedState(postsByKey)
    val latestRecord by rememberUpdatedState(onRecordReadingPosition)
    val latestRestorePending by rememberUpdatedState(restorePending)
    var unsavedScroll by remember(listState) { mutableStateOf(false) }
    val recordNow: () -> Unit = remember(listState, tabKey) {
        {
            val firstIdx = listState.firstVisibleItemIndex
            val top = listState.layoutInfo.visibleItemsInfo.firstNotNullOfOrNull { info ->
                (info.key as? String)?.let { latestPostsByKey[it] }?.let { info to it }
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
    // Flush immediately if Reed is backgrounded or swiped away mid-debounce.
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
        displayedPosts.forEachIndexed { index, post ->
            item(key = post.postKey, contentType = "post") {
                if (index == caughtUpIndex) {
                    CaughtUpDivider(gutter)
                }
                PostRow(
                    post = post,
                    saved = post.postKey in savedKeys,
                    images = images,
                    gutter = gutter,
                    nowMs = nowMs,
                    onOpenPost = onOpenPost,
                    onOpenAuthor = onOpenAuthor,
                    onOpenMention = onOpenMention,
                    onOpenUrl = onOpenUrl,
                    onOpenMedia = onOpenMedia,
                    onReply = onReply,
                    onToggleRepost = onToggleRepost,
                    onToggleLike = onToggleLike,
                    onToggleSaved = onToggleSaved,
                    onShare = onShare,
                    onOpenInX = onOpenInX,
                )
            }
            val gap = gapsByAfterPostId[post.postKey]
            if (gap != null) {
                // Stable per-gap key: loaded posts insert below this row without moving what's above it (§3).
                item(key = "gap:${gap.afterPostId}", contentType = "gap") {
                    GapRow(
                        filling = gap.afterPostId in fillingGapIds,
                        gutter = gutter,
                        onClick = { onFillGap(gap) },
                    )
                }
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

/** R2 "Load missed posts" marker: calm, full-width, 48 dp, fixed height in both states so nothing shifts (§3/§5). */
@Composable
private fun GapRow(filling: Boolean, gutter: Dp, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainerLowest)
            .padding(horizontal = gutter, vertical = Space.sm),
    ) {
        Surface(
            onClick = onClick,
            enabled = !filling,
            shape = PillShape,
            color = scheme.surfaceContainerHigh,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = TouchMin)
                .semantics {
                    contentDescription = if (filling) "Loading missed posts" else "Load missed posts"
                },
        ) {
            Row(
                modifier = Modifier.heightIn(min = TouchMin).padding(horizontal = Space.lg),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.sm, Alignment.CenterHorizontally),
            ) {
                // Same 18 dp slot in both states: the glyph swaps for the single inline spinner (§8).
                Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                    if (filling) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                    } else {
                        ReedIcon(
                            icon = ReedIcons.Refresh,
                            contentDescription = null,
                            tint = scheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Text(
                    text = if (filling) "Loading missed posts…" else "Load missed posts",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (filling) scheme.onSurfaceVariant else scheme.primary,
                )
            }
        }
    }
}

@Composable
private fun CaughtUpDivider(gutter: Dp) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainerLowest)
            .padding(horizontal = gutter, vertical = Space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HorizontalDivider(Modifier.weight(1f), color = scheme.outlineVariant)
        Text(
            text = "Caught up",
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Space.md),
        )
        HorizontalDivider(Modifier.weight(1f), color = scheme.outlineVariant)
    }
}

@Composable
private fun SavedList(
    listState: LazyListState,
    posts: List<Post>,
    savedKeys: Set<String>,
    snippets: Map<String, String>,
    query: String,
    images: ImageCache,
    gutter: Dp,
    topPadding: Dp,
    bottomPadding: Dp,
    nowMs: Long,
    onOpenPost: (Post) -> Unit,
    onOpenAuthor: (Author) -> Unit,
    onOpenMention: (Network, String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenMedia: (Post, Int, Boolean) -> Unit,
    onReply: (Post) -> Unit,
    onToggleRepost: (Post) -> Unit,
    onToggleLike: (Post) -> Unit,
    onToggleSaved: (Post) -> Unit,
    onShare: (Post) -> Unit,
    onOpenInX: (Post) -> Unit,
) {
    if (posts.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = topPadding, start = Space.xxl, end = Space.xxl),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (query.isBlank()) "Bookmark posts from Bluesky or X to read offline." else "No saved posts match \"$query\".",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        return
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = topPadding, bottom = bottomPadding),
    ) {
        itemsIndexed(posts, key = { _, p -> "saved:${p.postKey}" }) { _, post ->
            PostRow(
                post = post,
                saved = post.postKey in savedKeys,
                images = images,
                gutter = gutter,
                nowMs = nowMs,
                imageMatchSnippet = snippets[post.postKey],
                onOpenPost = onOpenPost,
                onOpenAuthor = onOpenAuthor,
                onOpenMention = onOpenMention,
                onOpenUrl = onOpenUrl,
                onOpenMedia = onOpenMedia,
                onReply = onReply,
                onToggleRepost = onToggleRepost,
                onToggleLike = onToggleLike,
                onToggleSaved = onToggleSaved,
                onShare = onShare,
                onOpenInX = onOpenInX,
            )
        }
    }
}

@Composable
private fun ThreadPane(
    listState: LazyListState,
    state: ThreadState,
    savedKeys: Set<String>,
    images: ImageCache,
    gutter: Dp,
    nowMs: Long,
    showBack: Boolean,
    onBack: () -> Unit,
    onLoadMoreX: () -> Unit,
    onOpenPost: (Post) -> Unit,
    onOpenAuthor: (Author) -> Unit,
    onOpenMention: (Network, String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenMedia: (Post, Int, Boolean) -> Unit,
    onReply: (Post) -> Unit,
    onToggleRepost: (Post) -> Unit,
    onToggleLike: (Post) -> Unit,
    onToggleSaved: (Post) -> Unit,
    onShare: (Post) -> Unit,
    onOpenInX: (Post) -> Unit,
) {
    val focusPost = state.focus
    if (focusPost?.network == Network.X) {
        LaunchedEffect(listState, state.replies.size) {
            snapshotFlow {
                val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                last to listState.layoutInfo.totalItemsCount
            }.collect { (last, total) ->
                if (total > 0 && last >= total - 4) onLoadMoreX()
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        LayerTopBar(
            title = "Thread",
            gutter = gutter,
            height = 56.dp,
            leadingIcon = if (showBack) ReedIcons.Back else null,
            leadingDescription = if (showBack) "Back" else null,
            onLeadingClick = if (showBack) onBack else null,
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (focusPost?.network == Network.X) {
                        LayerIconButton(
                            icon = ReedIcons.OpenExternal,
                            description = "Open in X",
                            onClick = { onOpenInX(focusPost) },
                        )
                    }
                    if (!showBack) {
                        LayerIconButton(ReedIcons.Close, "Close thread", onClick = onBack)
                    }
                }
            },
        )
        BusyLine(busy = state.loading)
        if (state.error != null) {
            Text(
                text = state.error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = gutter, vertical = Space.sm),
            )
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = Space.xxl),
        ) {
            // Ancestors are one conversation: no dividers between them, a quiet 2 dp rail in the
            // gutter links each avatar down to the focus post, and "Replying to" is implied.
            val hasFocus = state.focus != null
            itemsIndexed(state.parents, key = { _, p -> "parent:${p.postKey}" }) { idx, p ->
                PostRow(
                    post = p,
                    saved = p.postKey in savedKeys,
                    images = images,
                    gutter = gutter,
                    nowMs = nowMs,
                    showDivider = false,
                    railAbove = idx > 0,
                    railBelow = idx < state.parents.lastIndex || hasFocus,
                    showReplyContext = idx == 0,
                    onOpenPost = onOpenPost,
                    onOpenAuthor = onOpenAuthor,
                    onOpenMention = onOpenMention,
                    onOpenUrl = onOpenUrl,
                    onOpenMedia = onOpenMedia,
                    onReply = onReply,
                    onToggleRepost = onToggleRepost,
                    onToggleLike = onToggleLike,
                    onToggleSaved = onToggleSaved,
                    onShare = onShare,
                    onOpenInX = onOpenInX,
                )
            }
            val focus = state.focus
            if (focus != null) {
                item(key = "focus:${focus.postKey}") {
                    PostRow(
                        post = focus,
                        saved = focus.postKey in savedKeys,
                        images = images,
                        gutter = gutter,
                        nowMs = nowMs,
                        focused = true,
                        railAbove = state.parents.isNotEmpty(),
                        showReplyContext = state.parents.isEmpty(),
                        onOpenPost = {},
                        onOpenAuthor = onOpenAuthor,
                        onOpenMention = onOpenMention,
                        onOpenUrl = onOpenUrl,
                        onOpenMedia = onOpenMedia,
                        onReply = onReply,
                        onToggleRepost = onToggleRepost,
                        onToggleLike = onToggleLike,
                        onToggleSaved = onToggleSaved,
                        onShare = onShare,
                        onOpenInX = onOpenInX,
                    )
                }
            }
            if (state.replies.isNotEmpty()) {
                item(key = "replies_hdr") {
                    SectionTitle(
                        text = "Replies",
                        modifier = Modifier.padding(horizontal = gutter, vertical = Space.md),
                    )
                }
                val focusHandle = focus?.author?.handle?.removePrefix("@")
                itemsIndexed(state.replies, key = { _, p -> "reply:${p.postKey}" }) { _, p ->
                    PostRow(
                        post = p,
                        saved = p.postKey in savedKeys,
                        images = images,
                        gutter = gutter,
                        nowMs = nowMs,
                        // Direct replies to the focus need no "Replying to"; nested ones keep it.
                        showReplyContext = !p.replyToHandle.orEmpty().removePrefix("@")
                            .equals(focusHandle, ignoreCase = true),
                        onOpenPost = onOpenPost,
                        onOpenAuthor = onOpenAuthor,
                        onOpenMention = onOpenMention,
                        onOpenUrl = onOpenUrl,
                        onOpenMedia = onOpenMedia,
                        onReply = onReply,
                        onToggleRepost = onToggleRepost,
                        onToggleLike = onToggleLike,
                        onToggleSaved = onToggleSaved,
                        onShare = onShare,
                        onOpenInX = onOpenInX,
                    )
                }
            }
        }
    }
}

@Composable
private fun ProfilePane(
    listState: LazyListState,
    state: ProfileState,
    savedKeys: Set<String>,
    images: ImageCache,
    gutter: Dp,
    nowMs: Long,
    showBack: Boolean,
    onBack: () -> Unit,
    onToggleFollow: () -> Unit,
    onOpenInXProfile: () -> Unit,
    onLoadMore: () -> Unit,
    onOpenPost: (Post) -> Unit,
    onOpenAuthor: (Author) -> Unit,
    onOpenMention: (Network, String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenMedia: (Post, Int, Boolean) -> Unit,
    onReply: (Post) -> Unit,
    onToggleRepost: (Post) -> Unit,
    onToggleLike: (Post) -> Unit,
    onToggleSaved: (Post) -> Unit,
    onShare: (Post) -> Unit,
    onOpenInX: (Post) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val p = state.profile
    val avatarAuthor = remember(p) {
        Author(network = p.network, id = p.id, handle = p.handle, name = p.name, avatarUrl = p.avatarUrl)
    }
    LaunchedEffect(listState, state.posts.size, state.cursor) {
        snapshotFlow {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            last to listState.layoutInfo.totalItemsCount
        }.collect { (last, total) ->
            if (total > 1 && last >= total - 5 && (state.cursor != null || p.network == Network.X)) {
                onLoadMore()
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        LayerTopBar(
            title = p.name.ifBlank { "@${p.handle}" },
            subtitle = if (p.handle.isNotBlank()) "@${p.handle.removePrefix("@")}" else null,
            gutter = gutter,
            height = 56.dp,
            leadingIcon = if (showBack) ReedIcons.Back else null,
            leadingDescription = if (showBack) "Back" else null,
            onLeadingClick = if (showBack) onBack else null,
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (p.network == Network.X) {
                        LayerIconButton(
                            icon = ReedIcons.OpenExternal,
                            description = "Open in X",
                            onClick = onOpenInXProfile,
                        )
                    }
                    if (!showBack) {
                        LayerIconButton(ReedIcons.Close, "Close profile", onClick = onBack)
                    }
                }
            },
        )
        BusyLine(busy = state.loading)
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = Space.xxl),
        ) {
            item(key = "profile_header") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = gutter, vertical = Space.lg),
                    verticalArrangement = Arrangement.spacedBy(Space.sm),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        AuthorAvatar(author = avatarAuthor, images = images, size = 64.dp)
                        val showFollow = when (p.network) {
                            Network.BLUESKY -> !state.isSelf && p.id.startsWith("did:")
                            Network.X -> p.handle.isNotBlank()
                        }
                        if (showFollow) {
                            if (p.isFollowing) {
                                OutlinedButton(
                                    onClick = onToggleFollow,
                                    enabled = !state.followBusy,
                                    modifier = Modifier.heightIn(min = TouchMin),
                                ) {
                                    Text("Following")
                                }
                            } else {
                                Button(
                                    onClick = onToggleFollow,
                                    enabled = !state.followBusy,
                                    modifier = Modifier.heightIn(min = TouchMin),
                                ) {
                                    Text("Follow")
                                }
                            }
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                        Text(
                            text = p.name.ifBlank { p.handle },
                            style = MaterialTheme.typography.titleLarge,
                            color = scheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        ReedIcon(
                            icon = if (p.network == Network.BLUESKY) ReedIcons.Bluesky else ReedIcons.X,
                            contentDescription = p.network.label,
                            tint = scheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                        if (p.handle.isNotBlank()) {
                            Text(
                                text = "@${p.handle.removePrefix("@")}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        if (p.followedBy) {
                            Surface(shape = PillShape, color = scheme.surfaceContainerHigh) {
                                Text(
                                    text = "Follows you",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = Space.sm, vertical = Space.xs),
                                )
                            }
                        }
                    }

                    if (p.description.isNotBlank()) {
                        Text(
                            text = p.description,
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurface,
                        )
                    }

                    if (p.followersCount > 0 || p.followsCount > 0 || p.postsCount > 0 || !p.followersLabel.isNullOrBlank()) {
                        val flw = p.followersLabel ?: Format.compactCount(p.followersCount).ifEmpty { "0" }
                        val flg = p.followingLabel ?: Format.compactCount(p.followsCount).ifEmpty { "0" }
                        val stats = buildString {
                            append("$flw followers · $flg following")
                            if (p.postsCount > 0) {
                                append(" · ${Format.compactCount(p.postsCount)} posts")
                            }
                        }
                        Text(
                            text = stats,
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = scheme.onSurfaceVariant,
                        )
                    }

                    if (state.error != null) {
                        Text(
                            text = state.error,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.error,
                        )
                    }
                }
                HorizontalDivider(thickness = 1.dp, color = scheme.outlineVariant)
            }

            itemsIndexed(state.posts, key = { _, post -> "prof:${post.postKey}" }) { _, post ->
                PostRow(
                    post = post,
                    saved = post.postKey in savedKeys,
                    images = images,
                    gutter = gutter,
                    nowMs = nowMs,
                    onOpenPost = onOpenPost,
                    onOpenAuthor = onOpenAuthor,
                    onOpenMention = onOpenMention,
                    onOpenUrl = onOpenUrl,
                    onOpenMedia = onOpenMedia,
                    onReply = onReply,
                    onToggleRepost = onToggleRepost,
                    onToggleLike = onToggleLike,
                    onToggleSaved = onToggleSaved,
                    onShare = onShare,
                    onOpenInX = onOpenInX,
                )
            }

            if (state.cursor != null) {
                item(key = "prof_load_more") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = Space.lg),
                        contentAlignment = Alignment.Center,
                    ) {
                        OutlinedButton(
                            onClick = onLoadMore,
                            enabled = !state.loadingMore,
                            modifier = Modifier.heightIn(min = TouchMin),
                        ) {
                            Text(if (state.loadingMore) "Loading…" else "Load older posts")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyDetailPane(
    xConnected: Boolean,
    onOpenX: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = Space.xxl, vertical = Space.xxl),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Select a thread to read",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (xConnected) {
            Spacer(Modifier.height(Space.md))
            OutlinedButton(onClick = onOpenX, modifier = Modifier.heightIn(min = TouchMin)) {
                Text("Open live X in this pane")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AccountsSheet(
    bskyHandle: String?,
    bskyPds: String?,
    xState: XBridgeState,
    layerMode: LayerSyncMode,
    onDismiss: () -> Unit,
    onLoginBluesky: (String, String, String, (Result<*>) -> Unit) -> Unit,
    onLogoutBluesky: () -> Unit,
    onOpenXSignIn: () -> Unit,
    onBrowseX: () -> Unit,
    onSignOutX: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scheme = MaterialTheme.colorScheme
    var identifier by rememberSaveable { mutableStateOf("") }
    var appPassword by remember { mutableStateOf("") }
    var pds by rememberSaveable { mutableStateOf(SessionStore.DEFAULT_PDS) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.xl)
                .padding(bottom = Space.xxl),
            verticalArrangement = Arrangement.spacedBy(Space.lg),
        ) {
            Text("Accounts", style = MaterialTheme.typography.titleLarge)

            // Bluesky card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(TileShape)
                    .background(scheme.surfaceContainerLow)
                    .border(1.dp, scheme.outlineVariant, TileShape)
                    .padding(Space.lg),
                verticalArrangement = Arrangement.spacedBy(Space.sm),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ReedIcon(ReedIcons.Bluesky, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(Space.sm))
                    Text("Bluesky", style = MaterialTheme.typography.titleMedium)
                }
                if (bskyHandle != null) {
                    Text(
                        text = "Signed in as @$bskyHandle",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurface,
                    )
                    if (!bskyPds.isNullOrBlank()) {
                        Text(
                            text = bskyPds,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        onClick = onLogoutBluesky,
                        modifier = Modifier.heightIn(min = TouchMin),
                    ) {
                        Text("Sign out of Bluesky")
                    }
                } else {
                    Text(
                        text = "Sign in with your handle and a Bluesky App Password (stored in Android Keystore).",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = identifier,
                        onValueChange = { identifier = it; errorMsg = null },
                        label = { Text("Handle or email") },
                        placeholder = { Text("alice.bsky.social") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = appPassword,
                        onValueChange = { appPassword = it; errorMsg = null },
                        label = { Text("App Password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (showAdvanced) {
                        OutlinedTextField(
                            value = pds,
                            onValueChange = { pds = it },
                            label = { Text("PDS URL") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        TextButton(onClick = { showAdvanced = true }) {
                            Text("Custom PDS")
                        }
                    }
                    if (errorMsg != null) {
                        Text(
                            text = errorMsg.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.error,
                        )
                    }
                    Button(
                        onClick = {
                            if (identifier.isBlank() || appPassword.isBlank()) {
                                errorMsg = "Enter your handle and App Password"
                                return@Button
                            }
                            submitting = true
                            errorMsg = null
                            onLoginBluesky(identifier, appPassword, pds) { res ->
                                submitting = false
                                res.onFailure { errorMsg = it.message ?: "Sign-in failed" }
                                res.onSuccess {
                                    appPassword = ""
                                }
                            }
                        },
                        enabled = !submitting,
                        modifier = Modifier.heightIn(min = TouchMin),
                    ) {
                        Text(if (submitting) "Signing in…" else "Sign in to Bluesky")
                    }
                }
            }

            // X card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(TileShape)
                    .background(scheme.surfaceContainerLow)
                    .border(1.dp, scheme.outlineVariant, TileShape)
                    .padding(Space.lg),
                verticalArrangement = Arrangement.spacedBy(Space.sm),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ReedIcon(ReedIcons.X, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(Space.sm))
                    Text("X", style = MaterialTheme.typography.titleMedium)
                }
                val xConnected = xState == XBridgeState.READY || xState == XBridgeState.SYNCING
                Text(
                    text = if (xConnected) {
                        "Signed in via your visible X session. Reed reads posts X renders while you browse or refresh."
                    } else {
                        "Sign in directly on x.com inside Reed. Your session cookies never leave this device."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                    if (xConnected) {
                        FilledTonalButton(onClick = onBrowseX, modifier = Modifier.heightIn(min = TouchMin)) {
                            Text("Open X")
                        }
                        OutlinedButton(onClick = onSignOutX, modifier = Modifier.heightIn(min = TouchMin)) {
                            Text("Sign out")
                        }
                    } else {
                        Button(onClick = onOpenXSignIn, modifier = Modifier.heightIn(min = TouchMin)) {
                            Text("Sign in to X")
                        }
                    }
                }
            }

            // Honest Layer companion state (§11)
            Text(
                text = when (layerMode) {
                    LayerSyncMode.CONNECTED -> "Layer sync connected for Saved posts and Caught-up position."
                    LayerSyncMode.AVAILABLE -> "Layer is installed — grant Reed access in Layer to sync Saved posts."
                    LayerSyncMode.STANDALONE -> "Running standalone locally (Layer sync optional)."
                },
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReplySheet(
    parent: Post,
    onDismiss: () -> Unit,
    onSend: (String, (Result<Unit>) -> Unit) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var text by rememberSaveable(parent.postKey) { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val graphemes = remember(text) { countGraphemes(text) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.xl)
                .padding(bottom = Space.xxl),
            verticalArrangement = Arrangement.spacedBy(Space.md),
        ) {
            Text(
                text = "Reply to @${parent.author.handle.removePrefix("@")}",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = parent.text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            OutlinedTextField(
                value = text,
                onValueChange = { text = it; error = null },
                placeholder = { Text("Write your reply") },
                minLines = 3,
                maxLines = 6,
                modifier = Modifier.fillMaxWidth(),
            )
            if (error != null) {
                Text(error.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${300 - graphemes}",
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = if (graphemes > 300) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = {
                        sending = true
                        onSend(text) { res ->
                            sending = false
                            res.onSuccess { onDismiss() }
                            res.onFailure { error = it.message ?: "Reply failed" }
                        }
                    },
                    enabled = !sending && text.isNotBlank() && graphemes <= 300,
                    modifier = Modifier.heightIn(min = TouchMin),
                ) {
                    Text(if (sending) "Sending…" else "Reply")
                }
            }
        }
    }
}

private fun countGraphemes(text: String): Int {
    if (text.isEmpty()) return 0
    val it = BreakIterator.getCharacterInstance()
    it.setText(text)
    var count = 0
    while (it.next() != BreakIterator.DONE) count++
    return count
}
