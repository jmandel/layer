package dev.mandel.layer.reed.ui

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
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
import dev.mandel.layer.reed.ReedController
import dev.mandel.layer.reed.model.Author
import dev.mandel.layer.reed.model.FeedFilter
import dev.mandel.layer.reed.model.MediaItem
import dev.mandel.layer.reed.model.Network
import dev.mandel.layer.reed.model.Post
import dev.mandel.layer.reed.model.ProfileState
import dev.mandel.layer.reed.model.ReedTab
import dev.mandel.layer.reed.model.ThreadState
import dev.mandel.layer.reed.model.XBridgeState
import dev.mandel.layer.reed.net.SessionStore
import dev.mandel.layer.reed.net.XWebViewBridge
import dev.mandel.layer.reed.sync.LayerSyncMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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

        var tab by rememberSaveable { mutableStateOf(ReedTab.FEED) }
        var filter by rememberSaveable { mutableStateOf(FeedFilter.ALL) }
        var savedQuery by rememberSaveable { mutableStateOf("") }
        var accountsOpen by rememberSaveable { mutableStateOf(false) }
        var replyTarget by remember { mutableStateOf<Post?>(null) }
        var lightboxMedia by remember { mutableStateOf<MediaItem?>(null) }
        var pulledRefresh by remember { mutableStateOf(false) }

        // Hoist list states so tab switches and Fold/Unfold preserve exact reading position (§3).
        val uiScope = rememberCoroutineScope()
        val feedListState = rememberLazyListState()
        val savedListState = rememberLazyListState()
        val threadListState = remember(thread?.focusKey) { LazyListState() }
        val profileListState = remember(profile?.actorKey) { LazyListState() }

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
        val visibleSaved = remember(saved, savedQuery) {
            val q = savedQuery.trim().lowercase()
            if (q.isEmpty()) saved
            else saved.filter {
                it.text.lowercase().contains(q) ||
                    it.author.name.lowercase().contains(q) ||
                    it.author.handle.lowercase().contains(q)
            }
        }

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
                        val subtitle = when {
                            tab == ReedTab.SAVED -> "${saved.size} saved"
                            bskyConnected && xConnected -> "Bluesky · X"
                            bskyConnected -> "@${bskySession?.handle.orEmpty()}"
                            xConnected -> "X connected"
                            else -> null
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    uiScope.launch {
                                        if (tab == ReedTab.FEED) feedListState.scrollToItem(0)
                                        else savedListState.scrollToItem(0)
                                    }
                                },
                        ) {
                            LayerTopBar(
                                title = if (tab == ReedTab.FEED) "Reed" else "Saved",
                                gutter = paneGutter,
                                subtitle = subtitle,
                                trailing = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (tab == ReedTab.FEED) {
                                            LayerIconButton(
                                                icon = ReedIcons.Refresh,
                                                description = "Refresh feed",
                                                onClick = onRefreshAll,
                                            )
                                        }
                                        LayerIconButton(
                                            icon = ReedIcons.Account,
                                            description = "Accounts",
                                            onClick = { accountsOpen = true },
                                        )
                                    }
                                },
                            )
                        }

                        if (tab == ReedTab.FEED) {
                            SegPill(
                                selected = filter,
                                onSelect = { filter = it },
                                modifier = Modifier.padding(horizontal = paneGutter, vertical = Space.xs),
                            )
                        } else {
                            PillSearch(
                                query = savedQuery,
                                onQueryChange = { savedQuery = it },
                                placeholder = "Search saved posts",
                                modifier = Modifier.padding(horizontal = paneGutter, vertical = Space.xs),
                            )
                        }

                        BusyLine(busy = isFeedBusy)

                        if (tab == ReedTab.FEED && xDrift) {
                            QuietBanner(
                                text = "X's page layout shifted — open X directly to keep reading.",
                                actionLabel = "Open X",
                                gutter = paneGutter,
                                onAction = { onShowXOverlay("X") },
                            )
                        }

                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            when (tab) {
                                ReedTab.FEED -> PullToRefreshBox(
                                    isRefreshing = pulledRefresh && isSyncActive,
                                    onRefresh = {
                                        pulledRefresh = true
                                        onRefreshAll()
                                    },
                                    modifier = Modifier.fillMaxSize(),
                                ) {
                                    FeedList(
                                        listState = feedListState,
                                        posts = visiblePosts,
                                        savedKeys = savedKeys,
                                        caughtUpMs = caughtUpMs,
                                        loaded = loaded,
                                        initialLoading = isInitialEmptyLoading,
                                        hasAnyAccount = bskyConnected || xConnected,
                                        canLoadMoreBsky = filter != FeedFilter.X && bskySession != null && bskyCursor != null,
                                        canLoadMoreX = filter != FeedFilter.BLUESKY && xConnected,
                                        loadingMore = (filter != FeedFilter.X && bskyLoadingMore) ||
                                            (filter != FeedFilter.BLUESKY && xLoadingMore),
                                        images = images,
                                        gutter = paneGutter,
                                        nowMs = nowMs,
                                        onConnectBluesky = { accountsOpen = true },
                                        onSignInX = onOpenXSignIn,
                                        onLoadMoreBluesky = { controller.loadMoreBluesky() },
                                        onLoadMoreX = onLoadMoreX,
                                        onOpenPost = onOpenPost,
                                        onOpenAuthor = onOpenAuthor,
                                        onOpenMention = onOpenMention,
                                        onOpenUrl = onOpenUrl,
                                        onOpenMedia = { lightboxMedia = it },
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
                                    query = savedQuery,
                                    images = images,
                                    gutter = paneGutter,
                                    nowMs = nowMs,
                                    onOpenPost = onOpenPost,
                                    onOpenAuthor = onOpenAuthor,
                                    onOpenMention = onOpenMention,
                                    onOpenUrl = onOpenUrl,
                                    onOpenMedia = { lightboxMedia = it },
                                    onReply = { replyTarget = it },
                                    onToggleRepost = { controller.toggleRepost(it) },
                                    onToggleLike = { controller.toggleLike(it) },
                                    onToggleSaved = { controller.toggleSaved(it) },
                                    onShare = onShare,
                                    onOpenInX = onOpenInX,
                                )
                            }
                        }

                        NavigationBar(
                            containerColor = scheme.surfaceContainer,
                        ) {
                            NavigationBarItem(
                                selected = tab == ReedTab.FEED,
                                onClick = {
                                    if (tab == ReedTab.FEED) uiScope.launch { feedListState.scrollToItem(0) }
                                    else tab = ReedTab.FEED
                                },
                                icon = { ReedIcon(ReedIcons.Feed, contentDescription = null, modifier = Modifier.size(24.dp)) },
                                label = { Text("Feed") },
                            )
                            NavigationBarItem(
                                selected = tab == ReedTab.SAVED,
                                onClick = {
                                    if (tab == ReedTab.SAVED) uiScope.launch { savedListState.scrollToItem(0) }
                                    else tab = ReedTab.SAVED
                                },
                                icon = {
                                    ReedIcon(
                                        if (tab == ReedTab.SAVED) ReedIcons.BookmarkFilled else ReedIcons.Bookmark,
                                        contentDescription = null,
                                        modifier = Modifier.size(24.dp),
                                    )
                                },
                                label = { Text("Saved") },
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
                                    onOpenMedia = { lightboxMedia = it },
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
                                    onOpenMedia = { lightboxMedia = it },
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
                        onOpenMedia = { lightboxMedia = it },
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
                        onOpenMedia = { lightboxMedia = it },
                        onReply = { replyTarget = it },
                        onToggleRepost = { controller.toggleRepost(it) },
                        onToggleLike = { controller.toggleLike(it) },
                        onToggleSaved = { controller.toggleSaved(it) },
                        onShare = onShare,
                        onOpenInX = onOpenInX,
                    )
                }
            }

            SnackbarHost(
                hostState = snackbar,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 84.dp)
                    .zIndex(3f),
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

        val media = lightboxMedia
        if (media != null) {
            MediaLightbox(
                item = media,
                images = images,
                onDismiss = { lightboxMedia = null },
            )
        }
    }
}

@Composable
private fun SegPill(
    selected: FeedFilter,
    onSelect: (FeedFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(PillShape)
            .background(scheme.surfaceContainerHigh)
            .padding(Space.xs),
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        FeedFilter.entries.forEach { option ->
            val isSelected = option == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 40.dp)
                    .clip(PillShape)
                    .background(if (isSelected) scheme.secondaryContainer else Color.Transparent)
                    .clickable(role = Role.Tab) { onSelect(option) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = option.label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isSelected) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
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
    initialLoading: Boolean,
    hasAnyAccount: Boolean,
    canLoadMoreBsky: Boolean,
    canLoadMoreX: Boolean,
    loadingMore: Boolean,
    images: ImageCache,
    gutter: Dp,
    nowMs: Long,
    onConnectBluesky: () -> Unit,
    onSignInX: () -> Unit,
    onLoadMoreBluesky: () -> Unit,
    onLoadMoreX: (manual: Boolean) -> Unit,
    onOpenPost: (Post) -> Unit,
    onOpenAuthor: (Author) -> Unit,
    onOpenMention: (Network, String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenMedia: (MediaItem) -> Unit,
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
            )
            Spacer(Modifier.height(Space.sm))
            Text(
                text = if (hasAnyAccount) {
                    "Tap Refresh to pull Bluesky or open X to capture your timeline."
                } else {
                    "Read Bluesky and X in one chronological stream. Nothing autoplays, nothing nags."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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

    val caughtUpIndex = remember(displayedPosts, caughtUpMs) {
        if (caughtUpMs <= 0L) -1
        else {
            val idx = displayedPosts.indexOfFirst { it.sortAtMs <= caughtUpMs }
            if (idx > 0) idx else -1
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = Space.xl),
    ) {
        itemsIndexed(displayedPosts, key = { _, p -> p.postKey }) { index, post ->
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
    query: String,
    images: ImageCache,
    gutter: Dp,
    nowMs: Long,
    onOpenPost: (Post) -> Unit,
    onOpenAuthor: (Author) -> Unit,
    onOpenMention: (Network, String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenMedia: (MediaItem) -> Unit,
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
                .padding(horizontal = Space.xxl),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (query.isBlank()) "Bookmark posts from Bluesky or X to read offline." else "No saved posts match \"$query\".",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = Space.xl),
    ) {
        itemsIndexed(posts, key = { _, p -> "saved:${p.postKey}" }) { _, post ->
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
    onOpenMedia: (MediaItem) -> Unit,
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
            itemsIndexed(state.parents, key = { _, p -> "parent:${p.postKey}" }) { _, p ->
                PostRow(
                    post = p,
                    saved = p.postKey in savedKeys,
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
                itemsIndexed(state.replies, key = { _, p -> "reply:${p.postKey}" }) { _, p ->
                    PostRow(
                        post = p,
                        saved = p.postKey in savedKeys,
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
    onOpenMedia: (MediaItem) -> Unit,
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

@Composable
private fun MediaLightbox(
    item: MediaItem,
    images: ImageCache,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val bmp = rememberRemoteImage(item.url, images, maxDim = 1920)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.94f))
                .clickable(onClick = onDismiss),
        ) {
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = item.alt,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(Space.lg),
                )
            }
            LayerIconButton(
                icon = ReedIcons.Close,
                description = "Close image",
                tint = Color.White,
                onClick = onDismiss,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(Space.sm),
            )
            if (!item.alt.isNullOrBlank()) {
                Text(
                    text = item.alt,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.inverseOnSurface,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .navigationBarsPadding()
                        .fillMaxWidth()
                        .background(scheme.inverseSurface.copy(alpha = 0.88f))
                        .padding(Space.lg),
                )
            }
        }
    }
}
