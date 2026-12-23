package dev.mandel.layer.scroll.ui

import android.content.Intent
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.design.BusyLine
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.scroll.ai.AiDescribeState
import dev.mandel.layer.scroll.model.ImageInsight
import dev.mandel.layer.scroll.model.MediaItem
import dev.mandel.layer.scroll.model.Post
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
data class MediaViewerTarget(
    val post: Post,
    val startIndex: Int = 0,
    val startInReader: Boolean = false,
)

internal val READER_FONT_SIZES = listOf(16 to 24, 18 to 28, 21 to 32, 24 to 36)

/** Both layouts read author text, then selectable OCR, then the optional model explanation. */
@Composable
internal fun MediaViewerOverlay(
    target: MediaViewerTarget,
    images: ImageCache,
    insights: Map<String, ImageInsight>,
    ocrInFlight: Set<String>,
    ocrErrors: Map<String, String>,
    aiStates: Map<String, AiDescribeState>,
    layerAiCaps: Capabilities?,
    selectedAiProfileId: String?,
    fontStep: Int,
    onRefreshLayerCaps: () -> Unit,
    onRequestOcr: (List<String>, Boolean) -> Unit,
    onRequestAi: (url: String, postContext: String?, allowDownload: Boolean, force: Boolean, explicitProfileId: String?) -> Unit,
    onSelectAiProfile: (String?) -> Unit,
    onCancelAi: (url: String) -> Unit,
    onCycleFontStep: () -> Unit,
    onShowMessage: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val stills: List<MediaItem> = remember(target.post) { stillMedia(target.post.media) }
    if (stills.isEmpty()) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }

    val initialPage = stillIndex(target.post.media, target.startIndex)
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { stills.size })
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // PackageManager IPC stays off the main thread; until it answers we draw the standalone UI (§1, §11).
    val layerInstalled by produceState(initialValue = false, context) {
        value = withContext(Dispatchers.IO) { LayerInference.isAvailable(context) }
    }
    val layerAi = remember(layerInstalled, layerAiCaps) { LayerAiUi.from(layerInstalled, layerAiCaps) }

    // Refresh Layer inference capabilities whenever the viewer opens so newly connected models appear immediately.
    LaunchedEffect(target.post.postKey, layerInstalled) {
        if (layerInstalled) onRefreshLayerCaps()
    }

    // ...and again whenever we come back from Layer (approval / download / sign-in happen there).
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestRefresh by androidx.compose.runtime.rememberUpdatedState(onRefreshLayerCaps)
    DisposableEffect(lifecycleOwner, layerInstalled) {
        val lifecycle = lifecycleOwner.lifecycle
        var skipSyntheticResume = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (skipSyntheticResume) skipSyntheticResume = false
                else if (layerInstalled) latestRefresh()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // When the user leaves for Layer from an explanation card, retry that image as soon as Layer is ready.
    var awaitingLayerUrl by remember(target.post.postKey) { mutableStateOf<String?>(null) }
    LaunchedEffect(layerAi.mode, awaitingLayerUrl) {
        val url = awaitingLayerUrl ?: return@LaunchedEffect
        if (layerAi.mode == LayerAiMode.READY) {
            awaitingLayerUrl = null
            onRequestAi(url, target.post.text, false, true, null)
        }
    }
    val openLayer: (url: String, requestAccess: Boolean) -> Unit = { url, requestAccess ->
        awaitingLayerUrl = url
        val intent = LayerInference(context).settingsIntent()
            .putExtra(EXTRA_LAYER_REQUESTING_PACKAGE, context.packageName)
        if (requestAccess) intent.action = ACTION_LAYER_REQUEST_AI_ACCESS
        runCatching { context.startActivity(intent) }.onFailure {
            awaitingLayerUrl = null
            onShowMessage("Couldn't open Layer")
        }
    }

    // On compact screens, tapping or pinching an interleaved image opens full-screen zoom canvas.
    var zoomModalPage by remember(target.post.postKey) { mutableStateOf<Int?>(initialPage.takeUnless { target.startInReader }) }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val isWide = splitReader(maxWidth.value)
        LaunchedEffect(isWide) {
            if (isWide) {
                zoomModalPage?.let { pagerState.scrollToPage(it) }
                zoomModalPage = null
            }
        }
        val activeIdx = if (isWide) pagerState.currentPage.coerceIn(0, stills.lastIndex) else zoomModalPage ?: pagerState.currentPage
        val activeItem = stills[activeIdx]

        BackHandler {
            if (!isWide && zoomModalPage != null) {
                zoomModalPage = null
            } else {
                onDismiss()
            }
        }

        // Start fast verbatim OCR immediately for the active image, then remaining stills.
        LaunchedEffect(target.post.postKey, activeIdx, stills) {
            val ordered = buildList {
                add(stills[activeIdx].url)
                for (m in stills) {
                    if (m.url != stills[activeIdx].url) add(m.url)
                }
            }
            onRequestOcr(ordered, false)
        }

        // Start AI explanation for active image (uses Layer Gemma 4 if ready, else Gemini Nano).
        LaunchedEffect(activeItem.url) {
            val existing = insights[activeItem.url]?.aiDescription
            val aiState = aiStates[activeItem.url]
            if (existing.isNullOrBlank() && aiState == null) {
                onRequestAi(activeItem.url, target.post.text, false, false, null)
            }
        }

        val scheme = MaterialTheme.colorScheme
        val anyOcrBusy = stills.any { it.url in ocrInFlight }
        val anyAiInferenceBusy = stills.any {
            val st = aiStates[it.url]
            st is AiDescribeState.Checking || st is AiDescribeState.Streaming
        }

        // Pre-stitch OCR across pages with overlap deduplication.
        val pageTexts by produceState<List<String?>>(List(stills.size) { null }, stills, insights) {
            value = withContext(Dispatchers.Default) { readerText(stills.map { insights[it.url]?.ocrText }) }
        }

        Surface(
            color = scheme.surface,
            contentColor = scheme.onSurface,
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
            ) {
                // Single compact 52dp top bar (zero bottom bar anywhere).
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .padding(horizontal = Space.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LayerIconButton(
                        icon = ScrollIcons.Close,
                        description = "Close viewer",
                        tint = scheme.onSurface,
                        onClick = onDismiss,
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = Space.xs),
                    ) {
                        Text(
                            text = target.post.author.name.ifBlank { "@${target.post.author.handle}" },
                            style = MaterialTheme.typography.titleSmall,
                            color = scheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (stills.size > 1) {
                            Text(
                                text = if (isWide) "Image ${pagerState.currentPage + 1} of ${stills.size}" else "${stills.size} images",
                                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                    TextButton(
                        onClick = onCycleFontStep,
                        modifier = Modifier.heightIn(min = TouchMin),
                    ) {
                        Text(
                            text = "Aa",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        )
                    }
                    LayerIconButton(
                        icon = ScrollIcons.Copy,
                        description = "Copy text",
                        tint = scheme.onSurfaceVariant,
                        onClick = {
                            val copied = buildCopyableText(stills, insights)
                            if (copied.isBlank()) {
                                onShowMessage("No text ready to copy yet")
                            } else {
                                copyToClipboard(context, copied)
                                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                                    onShowMessage("Copied to clipboard")
                                }
                            }
                        },
                    )
                    LayerIconButton(
                        icon = ScrollIcons.Share,
                        description = "Share text",
                        tint = scheme.onSurfaceVariant,
                        onClick = {
                            val body = buildCopyableText(stills, insights)
                            val sharePayload = buildString {
                                if (body.isNotBlank()) {
                                    append(body)
                                    append("\n\n— ")
                                }
                                append("@${target.post.author.handle.removePrefix("@")} ")
                                append(target.post.url)
                            }
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, sharePayload)
                            }
                            runCatching { context.startActivity(Intent.createChooser(intent, "Share text")) }
                        },
                    )
                }

                // ONE single ambient progress hairline for the whole viewer (§8).
                BusyLine(busy = anyOcrBusy || anyAiInferenceBusy)

                // Body: unfolded 50/50 split OR compact interleaved flow
                if (isWide) {
                    var currentPageScale by remember { mutableFloatStateOf(1f) }
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .background(scheme.surfaceContainerLow),
                        ) {
                            HorizontalPager(
                                state = pagerState,
                                userScrollEnabled = currentPageScale <= 1.01f,
                                modifier = Modifier.fillMaxSize(),
                            ) { page ->
                                val item = stills[page]
                                ZoomableImagePage(
                                    item = item,
                                    images = images,
                                    isCurrentPage = page == pagerState.currentPage,
                                    pagerMidSwipe = {
                                        pagerState.isScrollInProgress &&
                                            abs(pagerState.currentPageOffsetFraction) > 0.05f
                                    },
                                    onScaleChanged = { s ->
                                        if (page == pagerState.currentPage) currentPageScale = s
                                    },
                                    onDismissFraction = {},
                                    onTap = {},
                                    onSwipeDismiss = {},
                                    dismissible = false,
                                )
                            }
                            if (currentPageScale > 1.01f) {
                                ScaleBadge(currentPageScale, Modifier.align(Alignment.BottomCenter).padding(Space.lg))
                            }
                        }
                        VerticalDivider(thickness = 1.dp, color = scheme.outlineVariant)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        ) {
                            SplitReaderColumn(
                                stills = stills,
                                activeIndex = pagerState.currentPage,
                                pageTexts = pageTexts,
                                insights = insights,
                                ocrInFlight = ocrInFlight,
                                ocrErrors = ocrErrors,
                                aiStates = aiStates,
                                layerAi = layerAi,
                                selectedAiProfileId = selectedAiProfileId,
                                fontStep = fontStep,
                                onSelectPage = { idx -> scope.launch { pagerState.animateScrollToPage(idx) } },
                                onRetryOcr = { url -> onRequestOcr(listOf(url), true) },
                                onTriggerAi = { url, allowDownload, force, profileId ->
                                    if (profileId != null) onSelectAiProfile(profileId)
                                    onRequestAi(url, target.post.text, allowDownload, force, profileId)
                                },
                                onOpenLayer = openLayer,
                                onCancelAi = onCancelAi,
                            )
                        }
                    }
                } else {
                    InterleavedReaderColumn(
                        post = target.post,
                        stills = stills,
                        startIndex = activeIdx,
                        pageTexts = pageTexts,
                        images = images,
                        insights = insights,
                        ocrInFlight = ocrInFlight,
                        ocrErrors = ocrErrors,
                        aiStates = aiStates,
                        layerAi = layerAi,
                        selectedAiProfileId = selectedAiProfileId,
                        fontStep = fontStep,
                        onOpenZoom = { idx -> zoomModalPage = idx },
                        onRetryOcr = { url -> onRequestOcr(listOf(url), true) },
                        onTriggerAi = { url, allowDownload, force, profileId ->
                            if (profileId != null) onSelectAiProfile(profileId)
                            onRequestAi(url, target.post.text, allowDownload, force, profileId)
                        },
                        onOpenLayer = openLayer,
                        onCancelAi = onCancelAi,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )
                }
            }
        }

        // Full-screen pinch-to-zoom & pan lightbox launched when tapping/pinching any inline image on compact screens.
        val zoomedStart = zoomModalPage
        if (!isWide && zoomedStart != null) {
            FullScreenZoomLightbox(
                stills = stills,
                startIndex = zoomedStart,
                images = images,
                onDismiss = { zoomModalPage = null },
            )
        }
    }
}
