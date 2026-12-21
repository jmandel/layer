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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mandel.layer.design.BusyLine
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.reed.ai.AiDescribeState
import dev.mandel.layer.reed.ai.OcrReflow
import dev.mandel.layer.reed.model.ImageInsight
import dev.mandel.layer.reed.model.MediaItem
import dev.mandel.layer.reed.model.Post
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
    fontStep: Int,
    onRequestOcr: (List<String>, Boolean) -> Unit,
    onRequestAi: (url: String, postContext: String?, allowDownload: Boolean, force: Boolean) -> Unit,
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

        // Start Gemini Nano explanation check for active image (never silently downloads models).
        LaunchedEffect(activeItem.url) {
            val existing = insights[activeItem.url]?.aiDescription
            val aiState = aiStates[activeItem.url]
            if (existing.isNullOrBlank() && aiState == null) {
                onRequestAi(activeItem.url, target.post.text, false, false)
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
                                fontStep = fontStep,
                                onSelectPage = { idx -> scope.launch { pagerState.animateScrollToPage(idx) } },
                                onRetryOcr = { url -> onRequestOcr(listOf(url), true) },
                                onTriggerAi = { url, allowDownload, force ->
                                    onRequestAi(url, target.post.text, allowDownload, force)
                                },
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
                        fontStep = fontStep,
                        onOpenZoom = { idx -> zoomModalPage = idx },
                        onRetryOcr = { url -> onRequestOcr(listOf(url), true) },
                        onTriggerAi = { url, allowDownload, force ->
                            onRequestAi(url, target.post.text, allowDownload, force)
                        },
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
    fontStep: Int,
    onOpenZoom: (Int) -> Unit,
    onRetryOcr: (String) -> Unit,
    onTriggerAi: (url: String, allowDownload: Boolean, force: Boolean) -> Unit,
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

                        // 3. On-device Gemini Nano visual explanation
                        val cachedDesc = insights[media.url]?.aiDescription
                        val aiState = aiStates[media.url]
                        if (idx == startIndex || !cachedDesc.isNullOrBlank() || aiState != null) {
                            GeminiNanoCard(
                                cachedDescription = cachedDesc,
                                state = aiState,
                                onDownload = { onTriggerAi(media.url, true, true) },
                                onRetry = { onTriggerAi(media.url, true, true) },
                                onCancel = { onCancelAi(media.url) },
                            )
                        } else {
                            DisableSelection {
                                TextButton(
                                    onClick = { onTriggerAi(media.url, false, false) },
                                    modifier = Modifier.heightIn(min = TouchMin),
                                ) {
                                    ReedIcon(
                                        icon = ReedIcons.Explain,
                                        contentDescription = null,
                                        tint = scheme.primary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(Space.xs))
                                    Text("Explain image ${idx + 1} with Gemini Nano")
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
    fontStep: Int,
    onSelectPage: (Int) -> Unit,
    onRetryOcr: (String) -> Unit,
    onTriggerAi: (url: String, allowDownload: Boolean, force: Boolean) -> Unit,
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
                                        .heightIn(min = 36.dp)
                                        .clip(PillShape)
                                        .clickable { onSelectPage(idx) },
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

                GeminiNanoCard(
                    cachedDescription = insights[activeItem.url]?.aiDescription,
                    state = aiStates[activeItem.url],
                    onDownload = { onTriggerAi(activeItem.url, true, true) },
                    onRetry = { onTriggerAi(activeItem.url, true, true) },
                    onCancel = { onCancelAi(activeItem.url) },
                )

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
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onRetry) {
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

@Composable
private fun GeminiNanoCard(
    cachedDescription: String?,
    state: AiDescribeState?,
    onDownload: () -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
) {
    // If Gemini Nano is permanently unavailable on this device and nothing is cached, stay quiet.
    if (cachedDescription.isNullOrBlank() && state is AiDescribeState.Unavailable) {
        return
    }
    val scheme = MaterialTheme.colorScheme
    val headerLabel = when (state) {
        is AiDescribeState.Streaming -> state.backend.label
        is AiDescribeState.Ready -> state.backend.label
        is AiDescribeState.Downloadable -> state.backend.label
        is AiDescribeState.Downloading -> state.backend.label
        else -> "Explanation · Gemini Nano"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(TileShape)
            .background(scheme.surfaceContainerHigh)
            .padding(Space.md),
        verticalArrangement = Arrangement.spacedBy(Space.sm),
    ) {
        DisableSelection {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ReedIcon(
                        icon = ReedIcons.Explain,
                        contentDescription = null,
                        tint = scheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(Space.xs))
                    Text(
                        text = "$headerLabel, on device",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant,
                    )
                }
                if (!cachedDescription.isNullOrBlank() || state is AiDescribeState.Ready) {
                    Text(
                        text = "Refresh",
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.primary,
                        modifier = Modifier
                            .clip(PillShape)
                            .clickable { onRetry() }
                            .padding(horizontal = Space.sm, vertical = Space.xs)
                            .semantics { contentDescription = "Regenerate on-device explanation" },
                    )
                }
            }
        }

        val displayText = when {
            state is AiDescribeState.Streaming && state.partialText.isNotBlank() -> state.partialText
            state is AiDescribeState.Ready && state.text.isNotBlank() -> state.text
            !cachedDescription.isNullOrBlank() -> cachedDescription
            else -> null
        }

        when {
            displayText != null -> {
                Text(
                    text = displayText,
                    style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 22.sp),
                    color = scheme.onSurface,
                )
            }
            state is AiDescribeState.Downloadable -> {
                DisableSelection {
                    Text(
                        text = "Download the on-device Gemini Nano assets once to explain charts, diagrams, and photos privately.",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    FilledTonalButton(
                        onClick = onDownload,
                        modifier = Modifier.heightIn(min = TouchMin),
                    ) {
                        Text("Download on-device model")
                    }
                }
            }
            state is AiDescribeState.Downloading -> {
                // Strict §8: NEVER render an indeterminate looping progress bar for a measurable download.
                var nowMs by remember(state.startedAtMs) { mutableLongStateOf(System.currentTimeMillis()) }
                LaunchedEffect(state.startedAtMs) {
                    while (true) {
                        delay(1000L)
                        nowMs = System.currentTimeMillis()
                    }
                }
                val elapsedSec = ((nowMs - state.startedAtMs) / 1000L).coerceAtLeast(0L)
                val stalledSec = ((nowMs - state.lastProgressAtMs) / 1000L).coerceAtLeast(0L)

                DisableSelection {
                    when {
                        state.totalBytes > 0L -> {
                            val pct = (state.bytesDownloaded.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f)
                            val pctInt = (pct * 100f).toInt()
                            val suffix = if (stalledSec >= 15L && state.bytesDownloaded < state.totalBytes) {
                                " · stalled ${stalledSec}s"
                            } else ""
                            Text(
                                text = "Downloading Gemini Nano · ${formatBytes(state.bytesDownloaded)} / ${formatBytes(state.totalBytes)} ($pctInt%)$suffix",
                                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                color = scheme.onSurfaceVariant,
                            )
                            LinearProgressIndicator(
                                progress = { pct },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(4.dp),
                            )
                        }
                        state.bytesDownloaded > 0L -> {
                            val suffix = if (stalledSec >= 15L) " · stalled ${stalledSec}s" else ""
                            Text(
                                text = "Downloading Gemini Nano · ${formatBytes(state.bytesDownloaded)} received$suffix",
                                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        else -> {
                            val msg = if (elapsedSec >= 8L) {
                                "Waiting for Android AICore to start download (${elapsedSec}s). AICore may require Wi-Fi, charging, or free storage."
                            } else {
                                "Requesting download from Android AICore (${elapsedSec}s)…"
                            }
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = TouchMin)) {
                            Text("Cancel")
                        }
                    }
                }
            }
            state is AiDescribeState.Error -> {
                DisableSelection {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.sm),
                    ) {
                        Text(
                            text = state.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.error,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onRetry) {
                            Text("Retry")
                        }
                    }
                }
            }
            else -> {
                // Top BusyLine already owns the single progress indicator; keep card calm with text only (§8).
                DisableSelection {
                    Text(
                        text = "Analyzing image on device…",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
        }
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
