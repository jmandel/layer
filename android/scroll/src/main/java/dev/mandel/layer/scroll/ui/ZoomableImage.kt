package dev.mandel.layer.scroll.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.mandel.layer.scroll.model.MediaItem
import dev.mandel.layer.scroll.model.Post
import kotlin.math.abs
import kotlinx.coroutines.launch

@Stable
internal class ZoomState {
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

@Composable
internal fun ZoomableImagePage(
    item: MediaItem,
    images: ImageCache,
    isCurrentPage: Boolean,
    pagerMidSwipe: () -> Boolean,
    onScaleChanged: (Float) -> Unit,
    onDismissFraction: (Float) -> Unit,
    onTap: () -> Unit,
    onSwipeDismiss: () -> Unit,
    dismissible: Boolean = true,
) {
    // Show cached thumb immediately on frame 0, then swap to full-res (up to 2560px / name=large).
    val load = rememberMedia(item, images, full = true)
    val bmp = load.bitmap

    val zs = remember(item.url) { ZoomState() }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val dismissThresholdPx = with(density) { 120.dp.toPx() }
    val dismissRangePx = with(density) { 600.dp.toPx() }
    val touchSlopPx = with(density) { 8.dp.toPx() }

    val latestPagerMidSwipe by rememberUpdatedState(pagerMidSwipe)
    val latestOnScaleChanged by rememberUpdatedState(onScaleChanged)
    val latestOnDismissFraction by rememberUpdatedState(onDismissFraction)
    val latestOnTap by rememberUpdatedState(onTap)
    val latestOnSwipeDismiss by rememberUpdatedState(onSwipeDismiss)
    val latestDismissible by rememberUpdatedState(dismissible)

    LaunchedEffect(isCurrentPage) {
        if (!isCurrentPage && zs.scale != 1f) {
            zs.reset()
            latestOnScaleChanged(1f)
            latestOnDismissFraction(0f)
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
                            pressed >= 2 && !latestPagerMidSwipe() -> {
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
                                latestOnScaleChanged(newScale)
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
                                if (latestDismissible && (verticalDismiss ||
                                    (abs(dragAccum.y) > abs(dragAccum.x) * 1.5f && abs(dragAccum.y) > touchSlopPx))
                                ) {
                                    verticalDismiss = true
                                    zs.dismissDrag += panChange.y
                                    latestOnDismissFraction((abs(zs.dismissDrag) / dismissRangePx).coerceIn(0f, 1f))
                                    ev.changes.forEach { it.consume() }
                                }
                            }
                        }
                    } while (ev.changes.any { it.pressed })

                    if (zs.scale < 1f) {
                        zs.scale = 1f
                        zs.offset = Offset.Zero
                        latestOnScaleChanged(1f)
                    }
                    if (verticalDismiss) {
                        if (abs(zs.dismissDrag) > dismissThresholdPx) {
                            latestOnSwipeDismiss()
                        } else {
                            scope.launch {
                                val anim = Animatable(zs.dismissDrag)
                                anim.animateTo(0f, tween(160)) {
                                    zs.dismissDrag = value
                                    latestOnDismissFraction((abs(value) / dismissRangePx).coerceIn(0f, 1f))
                                }
                            }
                        }
                    }
                }
            }
            .pointerInput(item.url, bmp) {
                detectTapGestures(
                    onTap = { latestOnTap() },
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
                                latestOnScaleChanged(zs.scale)
                            }
                        }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        MediaRetry(load)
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
