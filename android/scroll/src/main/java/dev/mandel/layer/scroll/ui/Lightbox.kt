package dev.mandel.layer.scroll.ui

import android.app.Activity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.scroll.model.MediaItem
import kotlin.math.abs

@Composable
internal fun FullScreenZoomLightbox(
    stills: List<MediaItem>,
    startIndex: Int,
    images: ImageCache,
    onDismiss: () -> Unit,
) {
    val view = LocalView.current
    val night = isSystemInDarkTheme()
    DisposableEffect(view, night) {
        val window = (view.context as? Activity)?.window
        val bars = window?.let { WindowCompat.getInsetsController(it, view) }
        bars?.isAppearanceLightStatusBars = false
        bars?.isAppearanceLightNavigationBars = false
        onDispose {
            bars?.isAppearanceLightStatusBars = !night
            bars?.isAppearanceLightNavigationBars = !night
        }
    }
    val zoomPager = rememberPagerState(initialPage = startIndex.coerceIn(0, stills.lastIndex), pageCount = { stills.size })
    var currentScale by remember { mutableFloatStateOf(1f) }

    var chromeVisible by remember { mutableStateOf(true) }

    Surface(
        color = Color(0xff111317),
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
                    onDismissFraction = {},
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
                        icon = ScrollIcons.Close,
                        description = "Close zoom view",
                        tint = Color.White,
                        onClick = onDismiss,
                    )
                    if (currentScale > 1.01f) ScaleBadge(currentScale) else if (stills.size > 1) {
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
internal fun InlineZoomTriggerImage(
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
            color = scheme.inverseSurface,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(Space.sm),
        ) {
            ScrollIcon(ScrollIcons.Expand, null, Modifier.padding(10.dp).size(18.dp), scheme.inverseOnSurface)
        }
    }
}

@Composable
internal fun ScaleBadge(scale: Float, modifier: Modifier = Modifier) {
    Surface(shape = PillShape, color = Color(0xff292b30), modifier = modifier) {
        Row(Modifier.padding(horizontal = Space.md, vertical = Space.sm), verticalAlignment = Alignment.CenterVertically) {
            ScrollIcon(ScrollIcons.Expand, null, Modifier.size(18.dp), Color.White)
            Spacer(Modifier.width(Space.sm))
            Text("%.1fx".format(scale), color = Color.White, style = MaterialTheme.typography.labelLarge)
        }
    }
}
