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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.layout.onSizeChanged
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
import kotlinx.coroutines.launch
import kotlin.math.abs

enum class MediaViewerMode(val label: String) {
    IMAGE("Image"),
    SPLIT("Split"),
    READER("Read"),
}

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
 * Full-window opaque Media Viewer + Pinch-to-Zoom Lightbox + Dual-Engine Reader Mode
 * (fast ML Kit OCR transcription + on-device Gemini Nano visual explanation).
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

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val isWide = maxWidth >= 600.dp
        var mode by remember(target.post.postKey, target.startInReader, isWide) {
            mutableStateOf(
                when {
                    isWide -> MediaViewerMode.SPLIT
                    target.startInReader -> MediaViewerMode.READER
                    else -> MediaViewerMode.IMAGE
                },
            )
        }
        var chromeVisible by remember { mutableStateOf(true) }
        var currentPageScale by remember { mutableFloatStateOf(1f) }
        var dismissFraction by remember { mutableFloatStateOf(0f) }

        val activeItem = stills[pagerState.currentPage.coerceIn(0, stills.lastIndex)]
        val readerVisible = mode == MediaViewerMode.READER || mode == MediaViewerMode.SPLIT

        // Back undoes Image -> Reader flip when entered from Image; otherwise closes viewer.
        BackHandler {
            if (!isWide && !target.startInReader && mode == MediaViewerMode.READER) {
                mode = MediaViewerMode.IMAGE
            } else {
                onDismiss()
            }
        }

        // Kick off OCR for active page first, then remaining stills whenever Reader is open.
        LaunchedEffect(readerVisible, pagerState.currentPage, stills) {
            if (readerVisible) {
                val ordered = buildList {
                    add(activeItem.url)
                    for (m in stills) {
                        if (m.url != activeItem.url) add(m.url)
                    }
                }
                onRequestOcr(ordered, false)
            }
        }

        // Kick off Gemini Nano explanation for the active page when Reader is visible (never silently downloads).
        LaunchedEffect(readerVisible, activeItem.url) {
            if (readerVisible) {
                val existing = insights[activeItem.url]?.aiDescription
                val aiState = aiStates[activeItem.url]
                if (existing.isNullOrBlank() && aiState == null) {
                    onRequestAi(activeItem.url, target.post.text, false, false)
                }
            }
        }

        val scheme = MaterialTheme.colorScheme
        val bgColor = if (mode == MediaViewerMode.IMAGE) {
            Color.Black.copy(alpha = (1f - dismissFraction).coerceIn(0.25f, 1f))
        } else {
            scheme.surface
        }

        Surface(
            color = bgColor,
            contentColor = if (mode == MediaViewerMode.IMAGE) Color.White else scheme.onSurface,
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
            ) {
                // Top bar (always visible in Reader/Split; tap-toggleable in Image mode)
                val showChrome = readerVisible || chromeVisible
                AnimatedVisibility(
                    visible = showChrome,
                    enter = fadeIn(tween(120)),
                    exit = fadeOut(tween(120)),
                ) {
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
                            tint = if (mode == MediaViewerMode.IMAGE) Color.White else scheme.onSurface,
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
                                color = if (mode == MediaViewerMode.IMAGE) Color.White else scheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (stills.size > 1) {
                                Text(
                                    text = "Image ${pagerState.currentPage + 1} of ${stills.size}",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                    color = if (mode == MediaViewerMode.IMAGE) Color.White.copy(alpha = 0.72f) else scheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (readerVisible) {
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
                    }
                }

                // Main canvas
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    when (mode) {
                        MediaViewerMode.IMAGE -> {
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
                                    onDismissFraction = { f ->
                                        if (page == pagerState.currentPage) dismissFraction = f
                                    },
                                    onTap = { chromeVisible = !chromeVisible },
                                    onSwipeDismiss = onDismiss,
                                )
                            }

                            // Bottom ALT peek in Image mode (tap to flip straight into Reader)
                            val altText = activeItem.alt
                            if (showChrome && !altText.isNullOrBlank()) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .fillMaxWidth()
                                        .background(Color.Black.copy(alpha = 0.72f))
                                        .clickable { mode = if (isWide) MediaViewerMode.SPLIT else MediaViewerMode.READER }
                                        .padding(horizontal = Space.lg, vertical = Space.md),
                                ) {
                                    Text(
                                        text = "ALT · $altText",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color.White.copy(alpha = 0.9f),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }

                        MediaViewerMode.READER -> {
                            ReaderPane(
                                post = target.post,
                                stills = stills,
                                activeIndex = pagerState.currentPage,
                                insights = insights,
                                ocrInFlight = ocrInFlight,
                                ocrErrors = ocrErrors,
                                aiStates = aiStates,
                                fontStep = fontStep,
                                isWide = isWide,
                                onSelectPage = { idx ->
                                    scope.launch { pagerState.animateScrollToPage(idx) }
                                },
                                onRetryOcr = { url -> onRequestOcr(listOf(url), true) },
                                onTriggerAi = { url, allowDownload, force ->
                                    onRequestAi(url, target.post.text, allowDownload, force)
                                },
                                onViewImage = { mode = MediaViewerMode.IMAGE },
                            )
                        }

                        MediaViewerMode.SPLIT -> {
                            Row(Modifier.fillMaxSize()) {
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
                                    ReaderPane(
                                        post = target.post,
                                        stills = stills,
                                        activeIndex = pagerState.currentPage,
                                        insights = insights,
                                        ocrInFlight = ocrInFlight,
                                        ocrErrors = ocrErrors,
                                        aiStates = aiStates,
                                        fontStep = fontStep,
                                        isWide = true,
                                        onSelectPage = { idx ->
                                            scope.launch { pagerState.animateScrollToPage(idx) }
                                        },
                                        onRetryOcr = { url -> onRequestOcr(listOf(url), true) },
                                        onTriggerAi = { url, allowDownload, force ->
                                            onRequestAi(url, target.post.text, allowDownload, force)
                                        },
                                        onViewImage = { mode = MediaViewerMode.IMAGE },
                                    )
                                }
                            }
                        }
                    }
                }

                // Thumb-zone bottom bar: instant 1-tap mode switch that never shifts position.
                AnimatedVisibility(
                    visible = showChrome,
                    enter = fadeIn(tween(120)),
                    exit = fadeOut(tween(120)),
                ) {
                    val options = remember(isWide) {
                        if (isWide) listOf(MediaViewerMode.IMAGE, MediaViewerMode.SPLIT, MediaViewerMode.READER)
                        else listOf(MediaViewerMode.IMAGE, MediaViewerMode.READER)
                    }
                    Surface(
                        color = if (mode == MediaViewerMode.IMAGE) Color(0xFF141414) else scheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Space.lg, vertical = Space.sm),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ViewerModePill(
                                options = options,
                                selected = mode,
                                darkOverlay = mode == MediaViewerMode.IMAGE,
                                onSelect = { next ->
                                    mode = next
                                    if (next != MediaViewerMode.IMAGE) chromeVisible = true
                                },
                                modifier = Modifier.widthIn(max = 320.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ViewerModePill(
    options: List<MediaViewerMode>,
    selected: MediaViewerMode,
    darkOverlay: Boolean,
    onSelect: (MediaViewerMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val trackColor = if (darkOverlay) Color.White.copy(alpha = 0.14f) else scheme.surfaceContainerHigh
    val activeBg = if (darkOverlay) Color.White.copy(alpha = 0.92f) else scheme.secondaryContainer
    val activeFg = if (darkOverlay) Color.Black else scheme.onSecondaryContainer
    val idleFg = if (darkOverlay) Color.White.copy(alpha = 0.85f) else scheme.onSurfaceVariant

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(PillShape)
            .background(trackColor)
            .padding(Space.xs),
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        for (opt in options) {
            val isSel = opt == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 40.dp)
                    .clip(PillShape)
                    .background(if (isSel) activeBg else Color.Transparent)
                    .clickable(role = Role.Tab) { onSelect(opt) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = opt.label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isSel) activeFg else idleFg,
                    maxLines = 1,
                )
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
                                // Horizontal 1-finger drag at 1x stays unconsumed for HorizontalPager.
                            }
                        }
                    } while (ev.changes.any { it.pressed })

                    // Settle after fingers lift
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
                                // Tall screenshot: zoom to fit container width comfortably.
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

@Composable
private fun ReaderPane(
    post: Post,
    stills: List<MediaItem>,
    activeIndex: Int,
    insights: Map<String, ImageInsight>,
    ocrInFlight: Set<String>,
    ocrErrors: Map<String, String>,
    aiStates: Map<String, AiDescribeState>,
    fontStep: Int,
    isWide: Boolean,
    onSelectPage: (Int) -> Unit,
    onRetryOcr: (String) -> Unit,
    onTriggerAi: (url: String, allowDownload: Boolean, force: Boolean) -> Unit,
    onViewImage: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val gutter = if (isWide) Space.xl else Space.lg
    val activeItem = stills[activeIndex.coerceIn(0, stills.lastIndex)]
    val anyOcrBusy = stills.any { it.url in ocrInFlight }
    val (fontSp, lineSp) = READER_FONT_SIZES[fontStep.coerceIn(0, READER_FONT_SIZES.lastIndex)]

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

    Column(Modifier.fillMaxSize()) {
        BusyLine(busy = anyOcrBusy)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            SelectionContainer {
                Column(
                    modifier = Modifier
                        .widthIn(max = 600.dp)
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = gutter, vertical = Space.lg),
                    verticalArrangement = Arrangement.spacedBy(Space.lg),
                ) {
                    // Page selector chips when a post has 2-4 images (for quick Gemini Nano per-image switch)
                    if (stills.size > 1) {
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

                    // 1. Author's ALT text (instant, if present)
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
                            Text(
                                text = "Author alt text",
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant,
                            )
                            Text(
                                text = activeItem.alt,
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurface,
                            )
                        }
                    }

                    // 2. On-device Gemini Nano visual explanation card
                    GeminiNanoCard(
                        imageUrl = activeItem.url,
                        cachedDescription = insights[activeItem.url]?.aiDescription,
                        state = aiStates[activeItem.url],
                        onDownload = { onTriggerAi(activeItem.url, true, true) },
                        onRetry = { onTriggerAi(activeItem.url, true, true) },
                    )

                    // 3. Verbatim transcribed text (stitched across all still images in the post)
                    val allDoneAndEmpty = stills.all {
                        val txt = insights[it.url]?.ocrText
                        txt != null && txt.isBlank() && it.url !in ocrInFlight && it.url !in ocrErrors
                    }

                    if (allDoneAndEmpty) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = Space.xl),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(Space.sm),
                        ) {
                            Text(
                                text = "No readable text in this image",
                                style = MaterialTheme.typography.titleSmall,
                                color = scheme.onSurfaceVariant,
                            )
                            if (!isWide) {
                                OutlinedButton(
                                    onClick = onViewImage,
                                    modifier = Modifier.heightIn(min = TouchMin),
                                ) {
                                    Text("View image")
                                }
                            }
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(Space.md)) {
                            Text(
                                text = if (stills.size > 1) "Text in images" else "Text in image",
                                style = MaterialTheme.typography.labelLarge,
                                color = scheme.primary,
                            )

                            stills.forEachIndexed { idx, media ->
                                val txt = pageTexts[idx]
                                val busy = media.url in ocrInFlight
                                val err = ocrErrors[media.url]

                                if (stills.size > 1) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = if (idx > 0) Space.sm else 0.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "Image ${idx + 1}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (idx == activeIndex) scheme.primary else scheme.onSurfaceVariant,
                                        )
                                        Spacer(Modifier.width(Space.sm))
                                        HorizontalDivider(Modifier.weight(1f), color = scheme.outlineVariant.copy(alpha = 0.6f))
                                    }
                                }

                                when {
                                    !txt.isNullOrBlank() -> {
                                        val paragraphs = remember(txt) {
                                            txt.split(Regex("""\n{2,}""")).map { it.trim() }.filter { it.isNotEmpty() }
                                        }
                                        Column(verticalArrangement = Arrangement.spacedBy(Space.md)) {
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
                                        Text(
                                            text = if (stills.size > 1) "Reading image ${idx + 1}…" else "Reading text…",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = scheme.onSurfaceVariant,
                                        )
                                    }
                                    err != null -> {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(Space.sm),
                                        ) {
                                            Text(
                                                text = err,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = scheme.error,
                                                modifier = Modifier.weight(1f),
                                            )
                                            TextButton(onClick = { onRetryOcr(media.url) }) {
                                                Text("Retry")
                                            }
                                        }
                                    }
                                    txt != null -> {
                                        Text(
                                            text = "No text detected",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = scheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(Space.xl))
                }
            }
        }
    }
}

@Composable
private fun GeminiNanoCard(
    imageUrl: String,
    cachedDescription: String?,
    state: AiDescribeState?,
    onDownload: () -> Unit,
    onRetry: () -> Unit,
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
            state is AiDescribeState.Downloading -> {
                val pct = if (state.totalBytes > 0L) {
                    (state.bytesDownloaded.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f)
                } else null
                Text(
                    text = if (pct != null) "Downloading Gemini Nano… ${(pct * 100).toInt()}%" else "Preparing Gemini Nano…",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                if (pct != null) {
                    LinearProgressIndicator(
                        progress = { pct },
                        modifier = Modifier.fillMaxWidth().height(3.dp),
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(3.dp),
                    )
                }
            }
            state is AiDescribeState.Error -> {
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
            else -> {
                // Checking / waiting for first token (keyed on imageUrl)
                Text(
                    text = "Analyzing image on device…",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                )
            }
        }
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
