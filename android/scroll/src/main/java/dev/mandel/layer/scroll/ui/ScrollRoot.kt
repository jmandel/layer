package dev.mandel.layer.scroll.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.design.BusyLine
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerTheme
import dev.mandel.layer.design.LayerTopBar
import dev.mandel.layer.scroll.ScrollController
import dev.mandel.layer.scroll.model.XBridgeState
import dev.mandel.layer.scroll.net.XWebViewBridge
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun ScrollRoot(controller: ScrollController, images: ImageCache, actions: PostActions) {
    LayerTheme {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            ReadingWindow(controller, images, actions)
        }
    }
}

@Composable
internal fun ReadingWindow(controller: ScrollController, images: ImageCache, actions: PostActions) {
    val profile by controller.profile.collectAsState()
    val thread by controller.thread.collectAsState()
    val saved by controller.savedKeys.collectAsState()
    val pending by controller.pending.collectAsState()
    val savedKeys = remember(saved, pending) {
        if (pending.isEmpty()) saved else saved + pending.filterValues { it }.keys - pending.filterValues { !it }.keys
    }
    val xOpen by controller.x.xOverlayOpen.collectAsState()
    val xRoute by controller.x.xOverlayRoute.collectAsState()
    val xState by controller.x.xState.collectAsState()
    val bridge = actions.bridge
    LaunchedEffect(bridge, xOpen, xRoute) { bridge?.setOverlayVisible(xOpen, xRoute) }
    val snackbar = remember { SnackbarHostState() }
    val uiScope = rememberCoroutineScope()
    val status by controller.statusMessage.collectAsState()
    LaunchedEffect(status) {
        val message = status ?: return@LaunchedEffect
        val undo = controller.undo.value.takeIf { message == "Removed from Saved" }
        val response = snackbar.showSnackbar(message, actionLabel = undo?.let { "Undo" })
        if (response == SnackbarResult.ActionPerformed && undo != null) {
            controller.restoreBookmark(undo.first, undo.second)
        }
        controller.consumeStatus()
    }

    var viewingSaved by rememberSaveable { mutableStateOf(false) }
    val detailOpen = thread != null || profile != null
    BackHandler(enabled = xOpen || detailOpen || viewingSaved) {
        when {
            xOpen && bridge?.canGoBackInOverlay() == true -> bridge.goBackInOverlay()
            xOpen -> actions.closeX()
            detailOpen -> actions.backDetail()
            else -> viewingSaved = false
        }
    }
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(60_000)
            value = System.currentTimeMillis()
        }
    }
    val scheme = MaterialTheme.colorScheme
    val threadList = remember(thread?.focusKey) { LazyListState() }
    val profileList = remember(profile?.actorKey) { LazyListState() }
    Box(Modifier.fillMaxSize()) {
        // The measured host never leaves composition during navigation or a fold change.
        if (bridge != null || xOpen) XHost(bridge, controller, xOpen, xState, actions::closeX)
        BoxWithConstraints(Modifier.fillMaxSize().background(scheme.surface).safeDrawingPadding()) {
            val wide = splitFeed(maxWidth.value)
            val gutter = if (wide) 24.dp else 16.dp
            val listWidth = if (wide) (maxWidth - 1.dp) / 2 else maxWidth
            val viewer = actions.viewer
            Box(Modifier.width(listWidth).fillMaxHeight().covered(xOpen || viewer != null || (!wide && detailOpen))) {
                Timeline(controller, actions, images, now, savedKeys, viewingSaved,
                    onSaved = { viewingSaved = it }, selected = thread?.focusKey.takeIf { wide })
            }
            if (wide) VerticalDivider(Modifier.padding(start = listWidth), color = scheme.outlineVariant)
            if (wide || detailOpen) {
                Box(
                    Modifier.align(Alignment.CenterEnd).width(listWidth).fillMaxHeight()
                        .background(if (wide) scheme.surfaceContainerLow else scheme.surface)
                        .covered(xOpen || viewer != null),
                ) {
                    val person = profile
                    val conversation = thread
                    when {
                        person != null -> ProfilePane(
                            profileList, person, savedKeys, images, gutter, now, !wide, actions::backDetail,
                            onToggleFollow = {
                                if (controller.feed.bskySession.value == null) actions.accounts = true
                                else controller.mutations.toggleFollow()
                            },
                            onOpenInXProfile = {
                                val handle = person.profile.handle.removePrefix("@")
                                actions.showRoute(handle, "https://x.com/$handle")
                            },
                            onLoadMore = { controller.detail.loadMoreProfilePosts { bridge?.scrollRouteMore() } },
                            actions = actions,
                        )
                        conversation != null -> ThreadPane(
                            threadList, conversation, savedKeys, images, gutter, now, !wide,
                            actions::backDetail, { bridge?.scrollRouteMore() }, actions,
                        )
                        else -> EmptyDetailPane(xState != XBridgeState.SIGNED_OUT) { actions.openX() }
                    }
                }
            }
        }
        actions.viewer?.let { target ->
            val reader = controller.reader
            MediaViewerOverlay(
                target, images, controller.imageInsights.collectAsState().value,
                reader.ocrInFlight.collectAsState().value, reader.ocrErrors.collectAsState().value,
                reader.aiDescribeStates.collectAsState().value, reader.layerAiCaps.collectAsState().value,
                reader.selectedAiProfileId.collectAsState().value, reader.readerFontStep.collectAsState().value,
                reader::refreshLayerAiCapabilities, reader::requestOcr, reader::requestAiDescription,
                reader::selectAiProfile, reader::cancelAiDescription, reader::cycleReaderFontStep,
                onShowMessage = { uiScope.launch { snackbar.showSnackbar(it) } },
                onDismiss = { actions.viewer = null }, modifier = Modifier.zIndex(4f),
            )
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp).zIndex(5f))
    }
    if (actions.accounts) {
        val context = LocalContext.current
        val session by controller.feed.bskySession.collectAsState()
        AccountsSheet(
            session?.handle, session?.pds, xState, controller.layerSync.status.collectAsState().value,
            onImport = {
                uiScope.launch {
                    runCatching {
                        controller.layerSync.requestImport()
                        context.startActivity(LayerClient.accessIntent())
                    }.onFailure { snackbar.showSnackbar("Couldn’t open Layer access") }
                }
            },
            onRetry = controller::sync,
            layerMode = controller.layerMode.collectAsState().value,
            onDismiss = { actions.accounts = false },
            onLoginBluesky = { id, pw, pds, cb -> controller.feed.loginBluesky(id, pw, pds, cb) },
            onLogoutBluesky = controller.feed::logoutBluesky,
            onOpenXSignIn = { actions.openX(true) },
            onBrowseX = { actions.openX() },
            onSignOutX = { bridge?.clearSession(); controller.x.clearXCache() },
        )
    }
    actions.reply?.let { post ->
        ReplySheet(post, { actions.reply = null }) { text, done -> controller.mutations.sendReply(post, text, done) }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.covered(hidden: Boolean): Modifier =
    if (hidden) clearAndSetSemantics { invisibleToUser() } else this

@Composable
internal fun XHost(bridge: XWebViewBridge?, controller: ScrollController, visible: Boolean, state: XBridgeState, close: () -> Unit) {
    Column(
        Modifier.fillMaxSize().zIndex(if (visible) 3f else -1f)
            .background(MaterialTheme.colorScheme.surface).safeDrawingPadding().covered(!visible),
    ) {
        if (visible) {
            LayerTopBar(
                title = controller.x.xOverlayTitle.collectAsState().value, gutter = 16.dp,
                leadingIcon = ScrollIcons.Back, leadingDescription = "Return to Scroll",
                onLeadingClick = close,
                trailing = {
                    if (bridge != null) LayerIconButton(ScrollIcons.Refresh, "Reload X", onClick = bridge::reloadActive)
                },
            )
            BusyLine(busy = bridge == null || state == XBridgeState.SYNCING)
        }
        if (bridge != null) AndroidView(
            factory = { bridge.hostView },
            update = {
                it.importantForAccessibility = if (visible) android.view.View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                    else android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            },
            modifier = Modifier.fillMaxWidth().weight(1f),
        )
    }
}
