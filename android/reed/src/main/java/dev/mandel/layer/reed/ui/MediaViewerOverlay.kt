package dev.mandel.layer.reed.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.mandel.layer.client.inference.Availability
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.client.inference.Profile
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.design.BusyLine
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.reed.ReedController
import dev.mandel.layer.reed.ai.AiBackend
import dev.mandel.layer.reed.ai.AiDescribeState
import dev.mandel.layer.reed.ai.OcrReflow
import dev.mandel.layer.reed.model.ImageInsight
import dev.mandel.layer.reed.model.MediaItem
import dev.mandel.layer.reed.model.Post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs

@Immutable
data class MediaViewerTarget(
    val post: Post,
    val startIndex: Int = 0,
    val startInReader: Boolean = false,
)

@Stable
private class ZoomState {
    var scale by mutableFloatStateOf(1f)
    var offset by mutableStateOf(Offset.Zero)
    var dismissDrag by mutableFloatStateOf(0f)

    fun reset() {
        scale = 1f
        offset = Offset.Zero
        dismissDrag = 0f
    }

    fun clampOffset(
        candidate: Offset,
        currentScale: Float,
        container: IntSize,
        imgW: Int,
        imgH: Int,
    ): Offset {
        if (currentScale <= 1.01f || container.width <= 0 || container.height <= 0 || imgW <= 0 || imgH <= 0) {
            return Offset.Zero
        }
        val cw = container.width.toFloat()
        val ch = container.height.toFloat()
        val imgAspect = imgW.toFloat() / imgH.toFloat()
        val boxAspect = cw / ch
        val fittedW = if (imgAspect > boxAspect) cw else ch * imgAspect
        val fittedH = if (imgAspect > boxAspect) cw / imgAspect else ch
        val maxX = ((fittedW * currentScale - cw) / 2f).coerceAtLeast(0f)
        val maxY = ((fittedH * currentScale - ch) / 2f).coerceAtLeast(0f)
        return Offset(
            x = candidate.x.coerceIn(-maxX, maxX),
            y = candidate.y.coerceIn(-maxY, maxY),
        )
    }
}

private val READER_FONT_SIZES = listOf(16 to 24, 18 to 28, 21 to 32, 24 to 36)

/**
 * Unified, cleanly interleaved Media Viewer + Pinch-Zoom + Dual-Engine Reader Mode.
 *
 * - Zero bottom mode-switching bar: no tapping back and forth between Image and Read.
 * - Compact (<600dp): cleanly interleaved vertical scroll (Image -> Author ALT -> Gemini Nano
 *   explanation -> Reflowed OCR text -> Image 2 -> ...). Tapping or pinching any image expands
 *   it into a dedicated full-screen black pinch-to-zoom & pan canvas; Back or swipe-down returns.
 * - Unfolded Fold (>=600dp): 50/50 side-by-side split (full-height pinch-zoom pager on the left,
 *   Gemini Nano explanation + reflowed OCR text on the right).
 * - Strict §8 compliance: at most ONE ambient BusyLine at top for inference, and strictly real
 *   determinate MB/% progress (never an endless indeterminate loop) for Gemini Nano model downloads.
 */
@Composable
fun MediaViewerOverlay(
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
    val stills = remember(target.post) {
        target.post.media.filter { !it.isVideo }.ifEmpty { target.post.media }
    }
    if (stills.isEmpty()) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }

    val initialPage = target.startIndex.coerceIn(0, stills.lastIndex)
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
    var zoomModalPage by remember(target.post.postKey) { mutableStateOf<Int?>(null) }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val isWide = maxWidth >= 600.dp
        val activeIdx = if (isWide) pagerState.currentPage.coerceIn(0, stills.lastIndex) else initialPage
        val activeItem = stills[activeIdx]

        BackHandler {
            if (zoomModalPage != null) {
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
        val pageTexts = remember(stills, insights) {
            val raw = stills.map { insights[it.url]?.ocrText }
            buildList(raw.size) {
                var prevNonBlank: String? = null
                for (t in raw) {
                    if (t == null) {
                        add(null)
                    } else if (t.isBlank()) {
                        add("")
                    } else {
                        val deduped = prevNonBlank?.let { OcrReflow.dedupePageOverlap(it, t) } ?: t
                        add(deduped)
                        prevNonBlank = t
                    }
                }
            }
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
                        .heightIn(min = 52.dp)
                        .padding(horizontal = Space.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LayerIconButton(
                        icon = ReedIcons.Close,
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
                        icon = ReedIcons.Copy,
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
                        icon = ReedIcons.Share,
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
                                .background(Color.Black),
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
                                )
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
                        startIndex = initialPage,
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

@Composable
private fun FullScreenZoomLightbox(
    stills: List<MediaItem>,
    startIndex: Int,
    images: ImageCache,
    onDismiss: () -> Unit,
) {
    val zoomPager = rememberPagerState(initialPage = startIndex.coerceIn(0, stills.lastIndex), pageCount = { stills.size })
    var currentScale by remember { mutableFloatStateOf(1f) }
    var dismissFraction by remember { mutableFloatStateOf(0f) }
    var chromeVisible by remember { mutableStateOf(true) }

    Surface(
        color = Color.Black.copy(alpha = (1f - dismissFraction).coerceIn(0.25f, 1f)),
        modifier = Modifier.fillMaxSize(),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            HorizontalPager(
                state = zoomPager,
                userScrollEnabled = currentScale <= 1.01f,
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                val item = stills[page]
                ZoomableImagePage(
                    item = item,
                    images = images,
                    isCurrentPage = page == zoomPager.currentPage,
                    pagerMidSwipe = {
                        zoomPager.isScrollInProgress &&
                            abs(zoomPager.currentPageOffsetFraction) > 0.05f
                    },
                    onScaleChanged = { s ->
                        if (page == zoomPager.currentPage) currentScale = s
                    },
                    onDismissFraction = { f ->
                        if (page == zoomPager.currentPage) dismissFraction = f
                    },
                    onTap = { chromeVisible = !chromeVisible },
                    onSwipeDismiss = onDismiss,
                )
            }

            AnimatedVisibility(
                visible = chromeVisible,
                enter = fadeIn(tween(120)),
                exit = fadeOut(tween(120)),
                modifier = Modifier.align(Alignment.TopCenter),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Space.sm, vertical = Space.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    LayerIconButton(
                        icon = ReedIcons.Close,
                        description = "Close zoom view",
                        tint = Color.White,
                        onClick = onDismiss,
                    )
                    if (stills.size > 1) {
                        Surface(
                            shape = PillShape,
                            color = Color.Black.copy(alpha = 0.6f),
                        ) {
                            Text(
                                text = "${zoomPager.currentPage + 1} / ${stills.size}",
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = Space.md, vertical = Space.xs),
                            )
                        }
                    }
                    Spacer(Modifier.size(TouchMin))
                }
            }
        }
    }
}

@Composable
private fun InterleavedReaderColumn(
    post: Post,
    stills: List<MediaItem>,
    startIndex: Int,
    pageTexts: List<String?>,
    images: ImageCache,
    insights: Map<String, ImageInsight>,
    ocrInFlight: Set<String>,
    ocrErrors: Map<String, String>,
    aiStates: Map<String, AiDescribeState>,
    layerAi: LayerAiUi,
    selectedAiProfileId: String?,
    fontStep: Int,
    onOpenZoom: (Int) -> Unit,
    onRetryOcr: (String) -> Unit,
    onTriggerAi: (url: String, allowDownload: Boolean, force: Boolean, explicitProfileId: String?) -> Unit,
    onOpenLayer: (url: String, requestAccess: Boolean) -> Unit,
    onCancelAi: (url: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val (fontSp, lineSp) = READER_FONT_SIZES[fontStep.coerceIn(0, READER_FONT_SIZES.lastIndex)]
    val scrollState = rememberScrollState()
    var targetY by remember(post.postKey, startIndex) { mutableIntStateOf(-1) }
    var scrolledToStart by remember(post.postKey, startIndex) { mutableStateOf(startIndex == 0) }
    LaunchedEffect(targetY, scrolledToStart) {
        if (!scrolledToStart && targetY >= 0) {
            scrollState.scrollTo(targetY)
            scrolledToStart = true
        }
    }

    Box(
        modifier = modifier,
        contentAlignment = Alignment.TopCenter,
    ) {
        SelectionContainer {
            Column(
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(horizontal = Space.lg, vertical = Space.md),
                verticalArrangement = Arrangement.spacedBy(Space.lg),
            ) {
                stills.forEachIndexed { idx, media ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (idx == startIndex && startIndex > 0) {
                                    Modifier.onGloballyPositioned { coords ->
                                        if (targetY < 0) targetY = coords.positionInParent().y.toInt()
                                    }
                                } else Modifier,
                            ),
                        verticalArrangement = Arrangement.spacedBy(Space.md),
                    ) {
                        if (idx > 0) {
                            HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.7f))
                        }

                        if (stills.size > 1) {
                            DisableSelection {
                                Text(
                                    text = "Image ${idx + 1} of ${stills.size}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (idx == startIndex) scheme.primary else scheme.onSurfaceVariant,
                                )
                            }
                        }

                        // 1. Crisp inline image — tap or 2-finger pinch opens full-screen pinch-zoom & drag canvas.
                        DisableSelection {
                            InlineZoomTriggerImage(
                                item = media,
                                images = images,
                                onOpenZoom = { onOpenZoom(idx) },
                            )
                        }

                        // 2. Author's ALT text (instant, if present)
                        if (!media.alt.isNullOrBlank()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(TileShape)
                                    .background(scheme.surfaceContainerLow)
                                    .border(1.dp, scheme.outlineVariant, TileShape)
                                    .padding(Space.md),
                                verticalArrangement = Arrangement.spacedBy(Space.xs),
                            ) {
                                DisableSelection {
                                    Text(
                                        text = "Author alt text",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = scheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    text = media.alt,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = scheme.onSurface,
                                )
                            }
                        }

                        // 3. Visual explanation (Layer Gemma 4 / OpenRouter / ChatGPT, or standalone Gemini Nano)
                        val cachedDesc = insights[media.url]?.aiDescription
                        val aiState = aiStates[media.url]
                        if (idx == startIndex || !cachedDesc.isNullOrBlank() || aiState != null) {
                            ExplanationCard(
                                cachedDescription = cachedDesc,
                                state = aiState,
                                layerAi = layerAi,
                                selectedAiProfileId = selectedAiProfileId,
                                onDownloadNano = { onTriggerAi(media.url, true, true, ReedController.GEMINI_NANO_PROFILE_ID) },
                                onRetry = { onTriggerAi(media.url, true, true, selectedAiProfileId) },
                                onPickProfile = { pid -> onTriggerAi(media.url, false, true, pid) },
                                onOpenLayer = { requestAccess -> onOpenLayer(media.url, requestAccess) },
                                onCancel = { onCancelAi(media.url) },
                            )
                        } else {
                            DisableSelection {
                                TextButton(
                                    onClick = { onTriggerAi(media.url, false, false, null) },
                                    modifier = Modifier.heightIn(min = TouchMin),
                                ) {
                                    ReedIcon(
                                        icon = ReedIcons.Explain,
                                        contentDescription = null,
                                        tint = scheme.primary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(Space.xs))
                                    Text("Explain image ${idx + 1}")
                                }
                            }
                        }

                        // 4. Verbatim transcribed text directly beneath the image & explanation
                        OcrSection(
                            text = pageTexts[idx],
                            busy = media.url in ocrInFlight,
                            error = ocrErrors[media.url],
                            fontSp = fontSp,
                            lineSp = lineSp,
                            onRetry = { onRetryOcr(media.url) },
                        )
                    }
                }

                Spacer(Modifier.height(Space.xl))
            }
        }
    }
}

@Composable
private fun SplitReaderColumn(
    stills: List<MediaItem>,
    activeIndex: Int,
    pageTexts: List<String?>,
    insights: Map<String, ImageInsight>,
    ocrInFlight: Set<String>,
    ocrErrors: Map<String, String>,
    aiStates: Map<String, AiDescribeState>,
    layerAi: LayerAiUi,
    selectedAiProfileId: String?,
    fontStep: Int,
    onSelectPage: (Int) -> Unit,
    onRetryOcr: (String) -> Unit,
    onTriggerAi: (url: String, allowDownload: Boolean, force: Boolean, explicitProfileId: String?) -> Unit,
    onOpenLayer: (url: String, requestAccess: Boolean) -> Unit,
    onCancelAi: (url: String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val activeItem = stills[activeIndex.coerceIn(0, stills.lastIndex)]
    val (fontSp, lineSp) = READER_FONT_SIZES[fontStep.coerceIn(0, READER_FONT_SIZES.lastIndex)]

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        SelectionContainer {
            Column(
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Space.xl, vertical = Space.lg),
                verticalArrangement = Arrangement.spacedBy(Space.lg),
            ) {
                if (stills.size > 1) {
                    DisableSelection {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(Space.xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            stills.forEachIndexed { idx, _ ->
                                val selected = idx == activeIndex
                                Surface(
                                    shape = PillShape,
                                    color = if (selected) scheme.secondaryContainer else scheme.surfaceContainerHigh,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .heightIn(min = 36.dp)
                                        .clip(PillShape)
                                        .selectable(selected = selected, role = Role.Tab) { onSelectPage(idx) },
                                ) {
                                    Box(
                                        modifier = Modifier.padding(horizontal = Space.md, vertical = Space.xs),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = "Image ${idx + 1}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (selected) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (!activeItem.alt.isNullOrBlank()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(TileShape)
                            .background(scheme.surfaceContainerLow)
                            .border(1.dp, scheme.outlineVariant, TileShape)
                            .padding(Space.md),
                        verticalArrangement = Arrangement.spacedBy(Space.xs),
                    ) {
                        DisableSelection {
                            Text(
                                text = "Author alt text",
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = activeItem.alt,
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurface,
                        )
                    }
                }

                key(activeItem.url) {
                    ExplanationCard(
                        cachedDescription = insights[activeItem.url]?.aiDescription,
                        state = aiStates[activeItem.url],
                        layerAi = layerAi,
                        selectedAiProfileId = selectedAiProfileId,
                        onDownloadNano = { onTriggerAi(activeItem.url, true, true, ReedController.GEMINI_NANO_PROFILE_ID) },
                        onRetry = { onTriggerAi(activeItem.url, true, true, selectedAiProfileId) },
                        onPickProfile = { pid -> onTriggerAi(activeItem.url, false, true, pid) },
                        onOpenLayer = { requestAccess -> onOpenLayer(activeItem.url, requestAccess) },
                        onCancel = { onCancelAi(activeItem.url) },
                    )
                }

                OcrSection(
                    text = pageTexts[activeIndex.coerceIn(0, pageTexts.lastIndex)],
                    busy = activeItem.url in ocrInFlight,
                    error = ocrErrors[activeItem.url],
                    fontSp = fontSp,
                    lineSp = lineSp,
                    onRetry = { onRetryOcr(activeItem.url) },
                )

                Spacer(Modifier.height(Space.xl))
            }
        }
    }
}

@Composable
private fun InlineZoomTriggerImage(
    item: MediaItem,
    images: ImageCache,
    onOpenZoom: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var bmp by remember(item.url) {
        mutableStateOf(images.peek(item.url, 2560) ?: images.peek(item.thumbUrl, 960))
    }
    LaunchedEffect(item.url) {
        val full = images.load(item.url, maxDim = 2560)
        if (full != null) bmp = full
    }
    val ratio = remember(bmp, item.aspect) {
        val b = bmp
        when {
            b != null && b.width > 0 && b.height > 0 -> (b.width.toFloat() / b.height.toFloat()).coerceIn(0.65f, 2.2f)
            item.aspect != null -> item.aspect.coerceIn(0.65f, 2.2f)
            else -> 1.4f
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 420.dp)
            .aspectRatio(ratio, matchHeightConstraintsFirst = false)
            .clip(TileShape)
            .background(Color.Black)
            .pointerInput(item.url) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val ev = awaitPointerEvent()
                        if (ev.changes.count { it.pressed } >= 2) {
                            ev.changes.forEach { it.consume() }
                            onOpenZoom()
                            break
                        }
                    } while (ev.changes.any { it.pressed })
                }
            }
            .clickable(role = Role.Image, onClick = onOpenZoom)
            .semantics { contentDescription = (item.alt ?: "Image") + ". Tap or pinch to zoom." },
        contentAlignment = Alignment.Center,
    ) {
        val img = bmp
        if (img != null) {
            Image(
                bitmap = img,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Surface(
            shape = PillShape,
            color = scheme.inverseSurface.copy(alpha = 0.78f),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(Space.sm),
        ) {
            Text(
                text = "Tap to zoom",
                style = MaterialTheme.typography.labelSmall,
                color = scheme.inverseOnSurface,
                modifier = Modifier.padding(horizontal = Space.sm, vertical = Space.xs),
            )
        }
    }
}

@Composable
private fun OcrSection(
    text: String?,
    busy: Boolean,
    error: String?,
    fontSp: Int,
    lineSp: Int,
    onRetry: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    when {
        !text.isNullOrBlank() -> {
            val paragraphs = remember(text) {
                text.split(Regex("""\n{2,}""")).map { it.trim() }.filter { it.isNotEmpty() }
            }
            Column(verticalArrangement = Arrangement.spacedBy(Space.md)) {
                DisableSelection {
                    Text(
                        text = "Text in image",
                        style = MaterialTheme.typography.labelLarge,
                        color = scheme.primary,
                    )
                }
                for (para in paragraphs) {
                    Text(
                        text = para,
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontSize = fontSp.sp,
                            lineHeight = lineSp.sp,
                        ),
                        color = scheme.onSurface,
                    )
                }
            }
        }
        busy -> {
            DisableSelection {
                Text(
                    text = "Reading text…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
        error != null -> {
            DisableSelection {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.sm),
                ) {
                    Text(
                        text = friendlyOcrError(error),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onRetry, modifier = Modifier.heightIn(min = TouchMin)) {
                        Text("Retry")
                    }
                }
            }
        }
        text != null -> {
            DisableSelection {
                Text(
                    text = "No readable text detected in this image.",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Layer AI mode (one derived value used by every explanation surface, §11)
// ---------------------------------------------------------------------------------------------

/** Mirrors `AiModelsActivity.ACTION_REQUEST_ACCESS` / `EXTRA_REQUESTING_PACKAGE` in Layer. */
private const val ACTION_LAYER_REQUEST_AI_ACCESS = "dev.mandel.layer.action.REQUEST_AI_ACCESS"
private const val EXTRA_LAYER_REQUESTING_PACKAGE = "dev.mandel.layer.extra.REQUESTING_PACKAGE"

private enum class LayerAiMode {
    /** Layer absent, not yet checked, or its inference service didn't answer: standalone Gemini Nano only. */
    STANDALONE,

    /** Layer is here but hasn't allowed Reed to use AI yet. */
    NEEDS_APPROVAL,

    /** Reed is allowed, but Layer has no usable model (nothing downloaded / no account connected). */
    NEEDS_MODEL,

    /** At least one Layer profile can serve Reed right now. */
    READY,
}

@Immutable
private data class LayerAiUi(
    val mode: LayerAiMode,
    val profiles: List<Profile>,
    val modelDownloading: Boolean,
) {
    companion object {
        fun from(installed: Boolean, caps: Capabilities?): LayerAiUi {
            if (!installed || caps == null) return LayerAiUi(LayerAiMode.STANDALONE, emptyList(), false)
            val usable = caps.profiles.filter { p ->
                p.availability == Availability.READY && (if (p.local) caps.localGranted else caps.cloudGranted)
            }
            val downloading = caps.models.any { it.provider == Provider.GEMMA && it.availability == Availability.DOWNLOADING }
            val mode = when {
                !caps.localGranted && !caps.cloudGranted -> LayerAiMode.NEEDS_APPROVAL
                usable.isEmpty() -> LayerAiMode.NEEDS_MODEL
                else -> LayerAiMode.READY
            }
            return LayerAiUi(mode, usable, downloading)
        }
    }
}

/** Provenance like "Gemma 4 E2B · On device", "Claude Sonnet 4.6 · OpenRouter", "Gemini Nano · On device". */
private fun provenanceFor(state: AiDescribeState?, hasCached: Boolean, layerAi: LayerAiUi, selectedId: String?): String {
    fun layerLabel(route: String): String =
        if (" · " in route) route
        else layerAi.profiles.firstOrNull { it.label.startsWith(route) }?.label ?: route
    return when (state) {
        is AiDescribeState.Streaming ->
            if (state.backend == AiBackend.LAYER) layerLabel(state.routeLabel) else state.backend.label
        is AiDescribeState.Ready ->
            if (state.backend == AiBackend.LAYER) layerLabel(state.routeLabel) else state.backend.label
        is AiDescribeState.Downloadable, is AiDescribeState.Downloading -> AiBackend.PROMPT.label
        else -> when {
            hasCached -> "Saved explanation"
            selectedId == ReedController.GEMINI_NANO_PROFILE_ID -> AiBackend.PROMPT.label
            else -> layerAi.profiles.firstOrNull { it.id == selectedId }?.label ?: "Explanation"
        }
    }
}

/** OCR failures surface ML Kit / decoder exception text; map them to calm copy (§6). */
private fun friendlyOcrError(raw: String): String {
    val m = raw.lowercase(Locale.ROOT)
    return when {
        "load image" in m || "decode" in m -> "Couldn't load this image to read its text."
        "unavailable" in m || "download" in m || "module" in m -> "Text recognition isn't ready on this phone yet. Try again in a moment."
        else -> "Couldn't read the text in this image."
    }
}

/** Never show raw exception / HTTP / JSON strings (§6); keep the service's plain-English messages. */
private fun friendlyAiError(raw: String): String {
    val m = raw.lowercase(Locale.ROOT)
    val technical = raw.isBlank() || listOf(
        "exception", "http", "{", "java.", "kotlin.", "status code", "errno", "stack", "null",
    ).any { it in m }
    return when {
        "429" in m || "rate limit" in m || "quota" in m || "usage limit" in m ->
            "The provider's usage limit was reached. Try again later or switch models."
        "unable to resolve" in m || "failed to connect" in m || "timeout" in m || "timed out" in m || "network" in m ->
            "Couldn't reach the model. Check your connection and try again."
        technical -> "Couldn't explain this image. Try again or switch models."
        else -> raw.replace(" → AI & Models", "").trim()
    }
}

private fun layerActionLabel(layerAi: LayerAiUi): String = when (layerAi.mode) {
    LayerAiMode.NEEDS_APPROVAL -> "Allow in Layer"
    LayerAiMode.NEEDS_MODEL -> if (layerAi.modelDownloading) "Check Layer" else "Set up in Layer"
    else -> "Open Layer"
}

// ---------------------------------------------------------------------------------------------
// Explanation card
// ---------------------------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExplanationCard(
    cachedDescription: String?,
    state: AiDescribeState?,
    layerAi: LayerAiUi,
    selectedAiProfileId: String?,
    onDownloadNano: () -> Unit,
    onRetry: () -> Unit,
    onPickProfile: (String) -> Unit,
    onOpenLayer: (requestAccess: Boolean) -> Unit,
    onCancel: () -> Unit,
) {
    val layerOffered = layerAi.mode != LayerAiMode.STANDALONE
    // Standalone and Gemini Nano unsupported: stay completely quiet (§11).
    if (cachedDescription.isNullOrBlank() && state is AiDescribeState.Unavailable && !layerOffered) return

    val scheme = MaterialTheme.colorScheme
    var pickerOpen by remember { mutableStateOf(false) }
    val nanoId = ReedController.GEMINI_NANO_PROFILE_ID
    val canSwitch = layerOffered || layerAi.profiles.isNotEmpty()
    val requestAccess = layerAi.mode == LayerAiMode.NEEDS_APPROVAL

    val displayText = when {
        state is AiDescribeState.Streaming && state.partialText.isNotBlank() -> state.partialText
        state is AiDescribeState.Ready && state.text.isNotBlank() -> state.text
        !cachedDescription.isNullOrBlank() -> cachedDescription
        else -> null
    }
    val provenance = provenanceFor(state, !cachedDescription.isNullOrBlank(), layerAi, selectedAiProfileId)

    // A6: any in-flight explanation (Layer or Gemini Nano) gets an explicit, instant Stop (§4). The top BusyLine
    // stays the single ambient progress indicator, so Stop is a plain text button with no spinner (§8).
    val aiActive = state is AiDescribeState.Checking ||
        state is AiDescribeState.Streaming ||
        state is AiDescribeState.Downloading
    // After Stop the controller clears this image's state; remember that the user stopped it so the card reads
    // "Stopped" (with a way to restart) rather than a stale "Analyzing image…" that nothing is driving.
    var stoppedByUser by remember { mutableStateOf(false) }
    LaunchedEffect(state) { if (state != null) stoppedByUser = false }
    val stop: () -> Unit = {
        stoppedByUser = true
        onCancel()
    }
    val restart: () -> Unit = {
        stoppedByUser = false
        onRetry()
    }

    // Which chip reads as "current": explicit choice first, else whatever produced the text on screen.
    val currentId = selectedAiProfileId ?: when (state) {
        is AiDescribeState.Ready, is AiDescribeState.Streaming -> {
            val backend = (state as? AiDescribeState.Ready)?.backend ?: (state as AiDescribeState.Streaming).backend
            if (backend == AiBackend.LAYER) layerAi.profiles.firstOrNull { it.label == provenance }?.id else nanoId
        }
        is AiDescribeState.Downloadable, is AiDescribeState.Downloading -> nanoId
        else -> null
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(TileShape)
            .background(scheme.surfaceContainerHigh)
            .padding(start = Space.md, end = Space.xs, top = Space.xs, bottom = Space.md),
        verticalArrangement = Arrangement.spacedBy(Space.sm),
    ) {
        DisableSelection {
            // Header: icon + provenance badge, trailing Switch (or Regenerate when nothing to switch to).
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = TouchMin),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ReedIcon(
                    icon = ReedIcons.Explain,
                    contentDescription = null,
                    tint = scheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(Space.sm))
                Text(
                    text = buildAnnotatedString {
                        val name = provenance.substringBefore(" · ")
                        val rest = provenance.substringAfter(" · ", missingDelimiterValue = "")
                        withStyle(SpanStyle(color = scheme.onSurface, fontWeight = FontWeight.Medium)) { append(name) }
                        if (rest.isNotEmpty()) {
                            withStyle(SpanStyle(color = scheme.onSurfaceVariant)) { append(" · $rest") }
                        }
                    },
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { contentDescription = "Explained by $provenance" },
                )
                if (canSwitch) {
                    TextButton(
                        onClick = { pickerOpen = !pickerOpen },
                        modifier = Modifier.heightIn(min = TouchMin),
                    ) {
                        Text(if (pickerOpen) "Done" else "Switch")
                    }
                } else if (displayText != null && !aiActive) {
                    LayerIconButton(
                        icon = ReedIcons.Refresh,
                        description = "Regenerate explanation",
                        tint = scheme.onSurfaceVariant,
                        onClick = restart,
                    )
                }
                if (aiActive) {
                    TextButton(
                        onClick = stop,
                        modifier = Modifier
                            .heightIn(min = TouchMin)
                            .semantics { contentDescription = "Stop explaining this image" },
                    ) {
                        Text("Stop")
                    }
                }
            }

            AnimatedVisibility(
                visible = pickerOpen && canSwitch,
                enter = expandVertically(tween(180)) + fadeIn(tween(120)),
                exit = shrinkVertically(tween(180)) + fadeOut(tween(120)),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Space.sm),
                    modifier = Modifier.padding(end = Space.sm),
                ) {
                    for (prof in layerAi.profiles) {
                        ModelPickChip(
                            label = prof.label,
                            selected = currentId == prof.id,
                            onClick = {
                                pickerOpen = false
                                onPickProfile(prof.id)
                            },
                        )
                    }
                    ModelPickChip(
                        label = AiBackend.PROMPT.label,
                        selected = currentId == nanoId,
                        onClick = {
                            pickerOpen = false
                            onPickProfile(nanoId)
                        },
                    )
                    if (layerOffered) {
                        ModelPickChip(
                            label = when (layerAi.mode) {
                                LayerAiMode.NEEDS_APPROVAL -> "Use Layer AI…"
                                LayerAiMode.NEEDS_MODEL -> if (layerAi.modelDownloading) "Gemma 4 downloading in Layer…" else "Get models in Layer…"
                                else -> "More in Layer…"
                            },
                            selected = false,
                            accent = true,
                            onClick = {
                                pickerOpen = false
                                onOpenLayer(requestAccess)
                            },
                        )
                    }
                }
            }
        }

        Column(
            modifier = Modifier.padding(end = Space.sm),
            verticalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            when {
                displayText != null -> {
                    Text(
                        text = displayText,
                        style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 22.sp),
                        color = scheme.onSurface,
                    )
                }

                state is AiDescribeState.Downloadable -> DisableSelection {
                    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                        Text(
                            text = "Explain charts, diagrams and photos privately with Gemini Nano. " +
                                "Android downloads it once and keeps it on this phone.",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                            FilledTonalButton(onClick = onDownloadNano, modifier = Modifier.heightIn(min = TouchMin)) {
                                Text("Download Gemini Nano")
                            }
                            if (layerAi.mode == LayerAiMode.NEEDS_APPROVAL || layerAi.mode == LayerAiMode.NEEDS_MODEL) {
                                TextButton(onClick = { onOpenLayer(requestAccess) }, modifier = Modifier.heightIn(min = TouchMin)) {
                                    Text(if (requestAccess) "Use Layer AI" else layerActionLabel(layerAi))
                                }
                            }
                        }
                    }
                }

                state is AiDescribeState.Downloading -> DisableSelection {
                    NanoDownloadProgress(state = state)
                }

                state is AiDescribeState.Error -> DisableSelection {
                    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                        Text(
                            text = friendlyAiError(state.message),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.error,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                            if (state.openLayerSettings && layerOffered) {
                                FilledTonalButton(onClick = { onOpenLayer(requestAccess) }, modifier = Modifier.heightIn(min = TouchMin)) {
                                    Text(layerActionLabel(layerAi))
                                }
                            }
                            TextButton(onClick = restart, modifier = Modifier.heightIn(min = TouchMin)) { Text("Try again") }
                            if (currentId != nanoId) {
                                TextButton(onClick = { onPickProfile(nanoId) }, modifier = Modifier.heightIn(min = TouchMin)) {
                                    Text("Use Gemini Nano")
                                }
                            }
                        }
                    }
                }

                state is AiDescribeState.Unavailable -> DisableSelection {
                    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                        Text(
                            text = when (layerAi.mode) {
                                LayerAiMode.NEEDS_APPROVAL ->
                                    "Gemini Nano isn't available on this phone. Allow Reed to use Layer AI to explain images."
                                LayerAiMode.NEEDS_MODEL ->
                                    if (layerAi.modelDownloading) "Gemma 4 is still downloading in Layer. Reed will use it when it's ready."
                                    else "Gemini Nano isn't available on this phone. Download a model in Layer to explain images."
                                else -> "Gemini Nano isn't available on this phone. Switch to another model."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                        if (layerAi.mode == LayerAiMode.NEEDS_APPROVAL || layerAi.mode == LayerAiMode.NEEDS_MODEL) {
                            FilledTonalButton(onClick = { onOpenLayer(requestAccess) }, modifier = Modifier.heightIn(min = TouchMin)) {
                                Text(layerActionLabel(layerAi))
                            }
                        }
                    }
                }

                state == null && stoppedByUser -> DisableSelection {
                    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                        Text(
                            text = "Stopped.",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                        TextButton(onClick = restart, modifier = Modifier.heightIn(min = TouchMin)) {
                            Text("Explain again")
                        }
                    }
                }

                else -> DisableSelection {
                    // The viewer's top BusyLine owns the single progress indicator; the card stays text-only (§8).
                    Text(
                        text = (state as? AiDescribeState.Checking)?.label ?: "Analyzing image…",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Real, measured Gemini Nano download progress — never an indeterminate loop (§8). */
@Composable
private fun NanoDownloadProgress(state: AiDescribeState.Downloading) {
    val scheme = MaterialTheme.colorScheme
    var nowMs by remember(state.startedAtMs) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.startedAtMs) {
        while (true) {
            delay(1000L)
            nowMs = System.currentTimeMillis()
        }
    }
    val elapsedSec = ((nowMs - state.startedAtMs) / 1000L).coerceAtLeast(0L)
    val stalledSec = ((nowMs - state.lastProgressAtMs) / 1000L).coerceAtLeast(0L)
    val tnum = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")

    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        when {
            state.totalBytes > 0L -> {
                val pct = (state.bytesDownloaded.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f)
                val stall = if (stalledSec >= 15L && state.bytesDownloaded < state.totalBytes) " · waiting (${stalledSec}s)" else ""
                Text(
                    text = "Downloading Gemini Nano · ${formatBytes(state.bytesDownloaded)} / " +
                        "${formatBytes(state.totalBytes)} · ${(pct * 100f).toInt()}%$stall",
                    style = tnum,
                    color = scheme.onSurfaceVariant,
                )
                LinearProgressIndicator(
                    progress = { pct },
                    trackColor = scheme.surfaceContainerHighest,
                    drawStopIndicator = {},
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(PillShape),
                )
            }
            state.bytesDownloaded > 0L -> {
                val stall = if (stalledSec >= 15L) " · waiting (${stalledSec}s)" else ""
                Text(
                    text = "Downloading Gemini Nano · ${formatBytes(state.bytesDownloaded)} downloaded$stall",
                    style = tnum,
                    color = scheme.onSurfaceVariant,
                )
            }
            else -> {
                Text(
                    text = if (elapsedSec >= 8L) {
                        "Queued in Android AICore (${elapsedSec}s). It may wait for Wi-Fi, charging or free storage."
                    } else {
                        "Asking Android AICore to start the download (${elapsedSec}s)…"
                    },
                    style = tnum,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
        // Cancel lives in the card header as the single Stop control for every in-flight state (§4, A6).
    }
}

/** 36 dp pill inside a 48 dp touch target (§5). */
@Composable
private fun ModelPickChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    accent: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .heightIn(min = 36.dp)
            .clip(PillShape)
            .background(if (selected) scheme.secondaryContainer else scheme.surfaceContainerLowest)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = Space.md),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = when {
                selected -> scheme.onSecondaryContainer
                accent -> scheme.primary
                else -> scheme.onSurface
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ZoomableImagePage(
    item: MediaItem,
    images: ImageCache,
    isCurrentPage: Boolean,
    pagerMidSwipe: () -> Boolean,
    onScaleChanged: (Float) -> Unit,
    onDismissFraction: (Float) -> Unit,
    onTap: () -> Unit,
    onSwipeDismiss: () -> Unit,
) {
    // Show cached thumb immediately on frame 0, then swap to full-res (up to 2560px / name=large).
    var bmp by remember(item.url) {
        mutableStateOf(images.peek(item.url, 2560) ?: images.peek(item.thumbUrl, 960))
    }
    LaunchedEffect(item.url) {
        val full = images.load(item.url, maxDim = 2560)
        if (full != null) bmp = full
    }

    val zs = remember(item.url) { ZoomState() }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val dismissThresholdPx = with(density) { 120.dp.toPx() }
    val dismissRangePx = with(density) { 600.dp.toPx() }
    val touchSlopPx = with(density) { 8.dp.toPx() }

    LaunchedEffect(isCurrentPage) {
        if (!isCurrentPage && zs.scale != 1f) {
            zs.reset()
            onScaleChanged(1f)
            onDismissFraction(0f)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .onSizeChanged { containerSize = it }
            .pointerInput(item.url, bmp) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var verticalDismiss = false
                    var dragAccum = Offset.Zero
                    do {
                        val ev = awaitPointerEvent()
                        val pressed = ev.changes.count { it.pressed }
                        val imgW = bmp?.width ?: 0
                        val imgH = bmp?.height ?: 0
                        when {
                            pressed >= 2 && !pagerMidSwipe() -> {
                                val zoomChange = ev.calculateZoom()
                                val panChange = ev.calculatePan()
                                val centroid = ev.calculateCentroid(useCurrent = false)
                                val oldScale = zs.scale
                                val newScale = (oldScale * zoomChange).coerceIn(0.95f, 5f)
                                val center = Offset(containerSize.width / 2f, containerSize.height / 2f)
                                val ratio = if (oldScale > 0f) newScale / oldScale else 1f
                                val shifted = (zs.offset + panChange) * ratio +
                                    (centroid - center) * (1f - ratio)
                                zs.scale = newScale
                                zs.offset = zs.clampOffset(shifted, newScale, containerSize, imgW, imgH)
                                onScaleChanged(newScale)
                                ev.changes.forEach { it.consume() }
                            }
                            zs.scale > 1.01f -> {
                                val panChange = ev.calculatePan()
                                if (panChange != Offset.Zero) {
                                    zs.offset = zs.clampOffset(
                                        zs.offset + panChange,
                                        zs.scale,
                                        containerSize,
                                        imgW,
                                        imgH,
                                    )
                                    ev.changes.forEach { it.consume() }
                                }
                            }
                            else -> {
                                val panChange = ev.calculatePan()
                                dragAccum += panChange
                                if (verticalDismiss ||
                                    (abs(dragAccum.y) > abs(dragAccum.x) * 1.5f && abs(dragAccum.y) > touchSlopPx)
                                ) {
                                    verticalDismiss = true
                                    zs.dismissDrag += panChange.y
                                    onDismissFraction((abs(zs.dismissDrag) / dismissRangePx).coerceIn(0f, 1f))
                                    ev.changes.forEach { it.consume() }
                                }
                            }
                        }
                    } while (ev.changes.any { it.pressed })

                    if (zs.scale < 1f) {
                        zs.scale = 1f
                        zs.offset = Offset.Zero
                        onScaleChanged(1f)
                    }
                    if (verticalDismiss) {
                        if (abs(zs.dismissDrag) > dismissThresholdPx) {
                            onSwipeDismiss()
                        } else {
                            scope.launch {
                                val anim = Animatable(zs.dismissDrag)
                                anim.animateTo(0f, tween(160)) {
                                    zs.dismissDrag = value
                                    onDismissFraction((abs(value) / dismissRangePx).coerceIn(0f, 1f))
                                }
                            }
                        }
                    }
                }
            }
            .pointerInput(item.url, bmp) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = { tapPos ->
                        val imgW = bmp?.width ?: 0
                        val imgH = bmp?.height ?: 0
                        val cw = containerSize.width.toFloat()
                        val ch = containerSize.height.toFloat()
                        val targetScale = if (zs.scale > 1.15f) {
                            1f
                        } else if (imgW > 0 && imgH > 0 && cw > 0f && ch > 0f) {
                            val imgAspect = imgW.toFloat() / imgH.toFloat()
                            val boxAspect = cw / ch
                            if (imgAspect < 0.7f && boxAspect > imgAspect) {
                                (boxAspect / imgAspect).coerceIn(1.8f, 3.2f)
                            } else {
                                2.5f
                            }
                        } else {
                            2.5f
                        }
                        val center = Offset(cw / 2f, ch / 2f)
                        val startScale = zs.scale
                        val startOffset = zs.offset
                        val targetOffset = if (targetScale <= 1.01f) {
                            Offset.Zero
                        } else {
                            val ratio = targetScale / startScale
                            val raw = startOffset * ratio + (tapPos - center) * (1f - ratio)
                            zs.clampOffset(raw, targetScale, containerSize, imgW, imgH)
                        }
                        scope.launch {
                            val anim = Animatable(0f)
                            anim.animateTo(1f, tween(200)) {
                                val t = value
                                zs.scale = startScale + (targetScale - startScale) * t
                                zs.offset = Offset(
                                    startOffset.x + (targetOffset.x - startOffset.x) * t,
                                    startOffset.y + (targetOffset.y - startOffset.y) * t,
                                )
                                onScaleChanged(zs.scale)
                            }
                        }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        val image = bmp
        if (image != null) {
            Image(
                bitmap = image,
                contentDescription = item.alt ?: "Post image",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = zs.scale
                        scaleY = zs.scale
                        translationX = zs.offset.x
                        translationY = zs.offset.y + zs.dismissDrag
                    },
            )
        }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
        bytes >= 10 * mb -> String.format(Locale.US, "%.0f MB", bytes / mb)
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}

private fun buildCopyableText(
    stills: List<MediaItem>,
    insights: Map<String, ImageInsight>,
): String {
    val parts = ArrayList<String>()
    var prevOcr: String? = null
    stills.forEachIndexed { idx, media ->
        val ins = insights[media.url]
        val ocr = ins?.ocrText?.trim().orEmpty()
        val deduped = if (ocr.isNotEmpty()) {
            prevOcr?.let { OcrReflow.dedupePageOverlap(it, ocr) } ?: ocr
        } else ocr
        if (ocr.isNotEmpty()) prevOcr = ocr

        if (deduped.isNotEmpty()) {
            if (stills.size > 1) parts += "— Image ${idx + 1} —\n$deduped"
            else parts += deduped
        } else {
            val ai = ins?.aiDescription
            if (!ai.isNullOrBlank()) parts += ai
        }
    }
    return parts.joinToString("\n\n").trim()
}

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("Reed image text", text))
}
