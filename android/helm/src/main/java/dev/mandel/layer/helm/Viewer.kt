package dev.mandel.layer.helm

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.tween
import androidx.compose.animation.splineBasedDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * A picture to look at full screen: [file], or its page [page] when that's a
 * PDF. [preview] is shown while it loads. [at] is where the owner tapped it, and where it goes back to.
 */
class Shot(val about: String, val file: File, val page: Int? = null, val preview: ImageBitmap? = null, val at: () -> Rect)

class Viewing(val shots: List<Shot>, val first: Int)

/** How a picture is zoomed: [scale] times the size that fits, with its middle [off] pixels from the window's. */
data class Zoom(val scale: Float = 1f, val off: Offset = Offset.Zero) {
    /** Pinched by [by] around [at], a place measured from the window's middle, by fingers that also moved [pan]. */
    fun pinched(by: Float, at: Offset, pan: Offset, most: Float): Zoom {
        val s = (scale * by).coerceIn(1f, most)
        return Zoom(s, at - (at - pan - off) * (s / scale))
    }

    /** Moved so that a picture measuring [fit] unzoomed leaves no gap at an edge of [window] that it could fill. */
    fun within(window: Size, fit: Size): Zoom {
        val x = maxOf(0f, (fit.width * scale - window.width) / 2)
        val y = maxOf(0f, (fit.height * scale - window.height) / 2)
        return copy(off = Offset(off.x.coerceIn(-x, x), off.y.coerceIn(-y, y)))
    }

    fun toward(to: Zoom, k: Float) = Zoom(scale + (to.scale - scale) * k, lerp(off, to.off, k))
}

/** What a double tap zooms to. */
private const val NEAR = 2.5f

/** A picture as read, and how large it is when read whole. */
private class Read(val image: ImageBitmap, val full: Size)

/** Limit even a square sharp page to about 39 MiB at four bytes per pixel. */
private const val SIDE = 3_200f

/** Reads a picture just large enough to fill [window], or with none as sharp as there's room for. */
private fun Shot.read(window: Size?): Read? = runCatching {
    fun room(w: Int, h: Int) = SIDE / maxOf(w, h)
    fun size(full: Size): Pair<Int, Int> {
        val k = if (window == null) 1f else minOf(1f, window.width / full.width, window.height / full.height)
        return (full.width * k).toInt().coerceAtLeast(1) to (full.height * k).toInt().coerceAtLeast(1)
    }
    var full = Size.Zero
    val b = if (page == null) ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { d, info, _ ->
        full = info.size.let { Size(it.width.toFloat(), it.height.toFloat()) * minOf(1f, room(it.width, it.height)) }
        size(full).let { (w, h) -> d.setTargetSize(w, h) }
    } else PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use { r ->
        r.openPage(page).use { p ->
            full = Size(p.width.toFloat(), p.height.toFloat()) * room(p.width, p.height)
            val (w, h) = size(full)
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                it.eraseColor(android.graphics.Color.WHITE)
                p.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
        }
    }
    Read(b.asImageBitmap(), full)
}.getOrNull()

/** Pictures grown from where they were tapped to fill the window. Close it, or go back, to shrink them. */
@Composable
fun Viewer(viewing: Viewing, onClosed: () -> Unit) {
    Immersive()
    val keyboard = LocalSoftwareKeyboardController.current
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    val initialAt = remember(viewing) { viewing.shots.getOrNull(viewing.first)?.at?.invoke() ?: Rect.Zero }
    val animated = initialAt != Rect.Zero
    val open = remember { Animatable(if (animated) 0f else 1f) }
    val scope = rememberCoroutineScope()
    val pages = rememberPagerState(viewing.first) { viewing.shots.size }
    fun close() {
        val targetAt = viewing.shots.getOrNull(pages.currentPage)?.at?.invoke() ?: Rect.Zero
        if (targetAt == Rect.Zero) {
            onClosed()
        } else {
            scope.launch { open.animateTo(0f, tween(LayerMotion.Spatial, easing = LayerMotion.Easing)); onClosed() }
        }
    }
    LaunchedEffect(Unit) {
        if (ime.getBottom(density) > 0) keyboard?.hide()
        if (animated) open.animateTo(1f, tween(LayerMotion.Spatial, easing = LayerMotion.Easing))
    }
    BackHandler { close() }

    BoxWithConstraints(Modifier.fillMaxSize().drawBehind { drawRect(Color.Black, alpha = open.value) }) {
        val window = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        HorizontalPager(pages, Modifier.fillMaxSize(), pageSpacing = 16.dp) { i ->
            Page(
                viewing.shots[i], window, here = pages.settledPage == i, open = { open.value },
                turns = listOfNotNull(
                    if (i < viewing.shots.lastIndex) CustomAccessibilityAction("Next picture") { scope.launch { pages.animateScrollToPage(i + 1) }; true } else null,
                    if (i > 0) CustomAccessibilityAction("Previous picture") { scope.launch { pages.animateScrollToPage(i - 1) }; true } else null,
                ),
            )
        }
        val (measure, cutout) = rememberBarCutout(fullScreen = true)
        val left = (cutout as? CutoutLayout.Leading)?.insetDp ?: 0f
        val right = (cutout as? CutoutLayout.Trailing)?.insetDp ?: 0f
        val counter = if (cutout is CutoutLayout.Center) Modifier.widthIn(max = (cutout.leftWidthDp - 8f).dp) else Modifier
        Row(
            measure.fillMaxWidth().graphicsLayer { alpha = open.value }
                .padding(start = (left + 4f).dp, end = (right + 4f).dp, top = 4.dp),
            Arrangement.SpaceBetween, Alignment.CenterVertically,
        ) {
            if (viewing.shots.size > 1) Text(
                "${pages.currentPage + 1} of ${viewing.shots.size}",
                counter.padding(start = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }.clip(CircleShape).background(PILL).padding(horizontal = 12.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelLarge.tabular, color = Color.White, maxLines = 1,
            ) else Spacer(Modifier)
            Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = ::close).padding(6.dp).background(PILL, CircleShape), Alignment.Center) {
                Icon(painterResource(LayerIcons.Close), "Close", Modifier.size(20.dp), tint = Color.White)
            }
        }
    }
}

@Composable
private fun Page(shot: Shot, window: Size, here: Boolean, open: () -> Float, turns: List<CustomAccessibilityAction>) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    var zoom by remember { mutableStateOf(Zoom()) }
    var motion by remember { mutableStateOf<Job?>(null) }
    var fitted by remember { mutableStateOf(shot.preview?.let { Read(it, Size(it.width.toFloat(), it.height.toFloat())) }) }
    var sharp by remember { mutableStateOf<Read?>(null) }
    val zoomed = zoom.scale > 1f
    LaunchedEffect(window) { withContext(Dispatchers.IO) { shot.read(window) }?.let { fitted = it } }
    LaunchedEffect(here, zoomed, shot) {
        if (!here) sharp = null
        else if (zoomed && sharp == null) sharp = withContext(Dispatchers.IO) { shot.read(null) }
    }
    LaunchedEffect(here) { if (!here) { motion?.cancel(); zoom = Zoom() } }

    // A tiny picture fills the window only as far as it stays worth looking at.
    val full = (sharp ?: fitted)?.full
    val fit by rememberUpdatedState(if (full == null) window else full * minOf(window.width / full.width, window.height / full.height, density.density))
    val most by rememberUpdatedState(maxOf(4f, if (full == null) 0f else 2 * full.width / fit.width))
    LaunchedEffect(window, fit) { zoom = zoom.within(window, fit) }

    Canvas(
        Modifier.fillMaxSize().semantics { contentDescription = shot.about; customActions = turns }
            .pointerInput(window) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    motion?.cancel()
                    val speed = VelocityTracker()
                    var travelled = Offset.Zero
                    var moving = false
                    do {
                        val e = awaitPointerEvent()
                        val fingers = e.changes.filter { it.pressed }
                        // Unzoomed, one finger is for turning the page.
                        if (fingers.size < 2 && zoom.scale == 1f) continue
                        val at = e.calculateCentroid()
                        if (at == Offset.Unspecified) continue
                        val pan = e.calculatePan()
                        travelled += pan
                        if (fingers.size > 1 || travelled.getDistance() > viewConfiguration.touchSlop) moving = true
                        if (!moving) continue
                        zoom = zoom.pinched(e.calculateZoom(), at - window.center, pan, most).within(window, fit)
                        for (c in e.changes) if (c.positionChanged()) c.consume()
                        if (fingers.size == 1) speed.addPosition(fingers[0].uptimeMillis, fingers[0].position) else speed.resetTracking()
                    } while (e.changes.any { it.pressed })
                    if (moving && zoom.scale > 1f) {
                        val v = speed.calculateVelocity()
                        motion = scope.launch {
                            AnimationState(Offset.VectorConverter, zoom.off, Offset(v.x, v.y)).animateDecay(splineBasedDecay(density)) { zoom = zoom.copy(off = value).within(window, fit) }
                        }
                    }
                }
            }
            .pointerInput(window) {
                detectTapGestures(onDoubleTap = { p ->
                    val from = zoom
                    val to = if (from.scale > 1f) Zoom() else from.pinched(NEAR, p - window.center, Offset.Zero, most).within(window, fit)
                    motion?.cancel()
                    motion = scope.launch { animate(0f, 1f, animationSpec = tween(LayerMotion.Spatial, easing = LayerMotion.Easing)) { k, _ -> zoom = from.toward(to, k) } }
                })
            },
    ) {
        val read = (if (zoomed) sharp else null) ?: fitted ?: return@Canvas
        val k = open()
        val end = (fit * zoom.scale).let { Rect(window.center + zoom.off - Offset(it.width / 2, it.height / 2), it) }
        val box = if (k == 1f) end else lerp(shot.at(), end, k)
        // A thumbnail may show only the middle of the picture; it opens out as it grows.
        val whole = fit * maxOf(box.width / fit.width, box.height / fit.height)
        val outline = Path().apply { addRoundRect(RoundRect(box, CornerRadius(10.dp.toPx() * (1 - k)))) }
        clipPath(outline) {
            withTransform({
                translate(box.center.x - whole.width / 2, box.center.y - whole.height / 2)
                scale(whole.width / read.image.width, whole.height / read.image.height, Offset.Zero)
            }) { drawImage(read.image) }
        }
    }
}
