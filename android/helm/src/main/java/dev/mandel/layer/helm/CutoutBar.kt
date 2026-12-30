package dev.mandel.layer.helm

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerTopBar
import kotlin.math.roundToInt

internal val LocalFullScreen = compositionLocalOf { false }

internal data class CutoutRect(val left: Int, val top: Int, val right: Int, val bottom: Int)

internal sealed interface CutoutLayout {
    data object None : CutoutLayout
    data class Leading(val insetDp: Float, val heightDp: Float) : CutoutLayout
    data class Trailing(val insetDp: Float, val heightDp: Float) : CutoutLayout
    data class Center(val leftWidthDp: Float, val gapDp: Float, val rightWidthDp: Float, val heightDp: Float) : CutoutLayout
}

/**
 * Computes how a top bar spanning [barLeftPx]..[barLeftPx]+[barWidthPx] in window coordinates
 * should route around any overlapping top [cutouts] (camera punch-hole or corner cutout).
 */
internal fun resolveCutoutLayout(
    barLeftPx: Int,
    barWidthPx: Int,
    cutouts: List<CutoutRect>,
    density: Float,
): CutoutLayout {
    if (barWidthPx <= 0 || density <= 0f || cutouts.isEmpty()) return CutoutLayout.None
    val barRightPx = barLeftPx + barWidthPx
    val hits = cutouts.filter { it.bottom > 0 && it.top <= 4 && it.right > barLeftPx && it.left < barRightPx }
    if (hits.isEmpty()) return CutoutLayout.None
    val mergedLeft = hits.minOf { it.left }.coerceAtLeast(barLeftPx)
    val mergedRight = hits.maxOf { it.right }.coerceAtMost(barRightPx)
    val maxBottom = hits.maxOf { it.bottom }
    val widthDp = barWidthPx / density
    val localLeft = (mergedLeft - barLeftPx) / density
    val localRight = (mergedRight - barLeftPx) / density
    val heightDp = maxBottom / density
    val leftSpace = localLeft
    val rightSpace = widthDp - localRight
    return when {
        leftSpace >= 96f && rightSpace >= 96f -> CutoutLayout.Center(leftSpace, localRight - localLeft, rightSpace, heightDp)
        leftSpace < 96f && rightSpace >= 96f -> CutoutLayout.Leading(localRight, heightDp)
        rightSpace < 96f && leftSpace >= 96f -> CutoutLayout.Trailing(widthDp - localLeft, heightDp)
        else -> CutoutLayout.None
    }
}

@Composable
internal fun rememberBarCutout(fullScreen: Boolean = LocalFullScreen.current): Pair<Modifier, CutoutLayout> {
    val view = LocalView.current
    val density = LocalDensity.current.density
    var barLeft by remember { mutableIntStateOf(0) }
    var barWidth by remember { mutableIntStateOf(0) }
    val layout = if (!fullScreen) CutoutLayout.None else {
        val rects = view.rootWindowInsets?.displayCutout?.boundingRects.orEmpty().map {
            CutoutRect(it.left, it.top, it.right, it.bottom)
        }
        resolveCutoutLayout(barLeft, barWidth, rects, density)
    }
    val measure = Modifier.onGloballyPositioned { coords ->
        barLeft = coords.positionInWindow().x.roundToInt()
        barWidth = coords.size.width
    }
    return measure to layout
}

/**
 * Top bar that matches [LayerTopBar] normally, and when full-screen hides the status bar,
 * sits directly inside the top camera-cutout band so zero vertical height is wasted while
 * never overlapping a center or corner punch-hole camera.
 */
@Composable
internal fun CutoutTopBar(
    title: String,
    gutter: Dp,
    subtitle: String? = null,
    @DrawableRes leadingIcon: Int? = null,
    leadingDescription: String? = null,
    onLeadingClick: (() -> Unit)? = null,
    leadingTint: Color = MaterialTheme.colorScheme.onSurface,
    height: Dp = 56.dp,
    leadingBadge: Color? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val home = LocalHomeToggle.current
    val chrome = LocalPaneChrome.current?.takeIf { leadingIcon == LayerIcons.Back }
    // Beside its detail, what's open has nothing to go back to. The detail's own bar closes it.
    val bare = chrome?.active == true
    val replace = chrome != null && !chrome.active && !chrome.hasUp
    val icon = if (bare) null else if (replace) LayerIcons.Close else leadingIcon
    val description = if (replace) "Collapse detail" else leadingDescription
    val click = if (bare) null else if (replace) chrome.collapse else onLeadingClick
    val extra: (@Composable () -> Unit)? = if (chrome != null && !chrome.active && chrome.hasUp) {
        { LayerIconButton(LayerIcons.Close, "Collapse detail", chrome.collapse) }
    } else if (home?.shown == false && leadingIcon == LayerIcons.Back) {
        { HomeToggleButton(home) }
    } else null
    val (measure, cutout) = rememberBarCutout()
    Box(measure.fillMaxWidth()) {
        when (cutout) {
            CutoutLayout.None -> LayerTopBar(
                title = title,
                gutter = gutter,
                subtitle = subtitle,
                leadingIcon = icon,
                leadingDescription = description,
                onLeadingClick = click,
                leadingTint = leadingTint,
                leadingBadge = leadingBadge,
                afterLeading = extra,
                height = height,
                trailing = trailing,
            )
            is CutoutLayout.Leading -> Box(Modifier.padding(start = (cutout.insetDp + 4f).dp)) {
                LayerTopBar(
                    title = title,
                    gutter = gutter,
                    subtitle = subtitle,
                    leadingIcon = icon,
                    leadingDescription = description,
                    onLeadingClick = click,
                    leadingTint = leadingTint,
                    leadingBadge = leadingBadge,
                    afterLeading = extra,
                    height = maxOf(height, cutout.heightDp.dp),
                    trailing = trailing,
                )
            }
            is CutoutLayout.Trailing -> Box(Modifier.padding(end = (cutout.insetDp + 4f).dp)) {
                LayerTopBar(
                    title = title,
                    gutter = gutter,
                    subtitle = subtitle,
                    leadingIcon = icon,
                    leadingDescription = description,
                    onLeadingClick = click,
                    leadingTint = leadingTint,
                    leadingBadge = leadingBadge,
                    afterLeading = extra,
                    height = maxOf(height, cutout.heightDp.dp),
                    trailing = trailing,
                )
            }
            is CutoutLayout.Center -> {
                val barHeight = maxOf(height, cutout.heightDp.dp)
                val startPad = if (click != null) (gutter - 12.dp).coerceAtLeast(4.dp) else gutter
                val endPad = if (trailing != null) (gutter - 12.dp).coerceAtLeast(4.dp) else gutter
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = barHeight)
                        .padding(start = startPad, end = endPad),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        Modifier.width((cutout.leftWidthDp - startPad.value - 6f).coerceAtLeast(48f).dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (icon != null && click != null) {
                            IconButton(onClick = click, modifier = Modifier.size(48.dp)) {
                                Box {
                                    Icon(
                                        painterResource(icon),
                                        contentDescription = description,
                                        tint = leadingTint,
                                        modifier = Modifier.size(24.dp),
                                    )
                                    if (leadingBadge != null) Box(Modifier.align(Alignment.TopEnd).offset(3.dp, (-3).dp)
                                        .size(8.dp).background(leadingBadge, CircleShape))
                                }
                            }
                        }
                        extra?.invoke()
                        Column(Modifier.weight(1f).padding(start = if (icon != null) 4.dp else 0.dp)) {
                            Text(
                                title,
                                style = MaterialTheme.typography.titleLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.semantics { heading() },
                            )
                            if (subtitle != null) {
                                Text(
                                    subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.width((cutout.gapDp + 12f).dp))
                    Row(
                        Modifier.weight(1f),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (trailing != null) trailing()
                    }
                }
            }
        }
    }
}
