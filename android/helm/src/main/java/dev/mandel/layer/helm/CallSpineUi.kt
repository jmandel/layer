package dev.mandel.layer.helm

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mandel.layer.design.LayerMotion

@Composable
internal fun CallSpineHeader(spine: SpineState, index: CallSpine, gutter: Dp, header: @Composable () -> Unit) {
    val opacity by animateFloatAsState(if (spine.visible) 1f else 0f,
        tween(if (spine.visible) LayerMotion.Quick else LayerMotion.Standard), label = "Call masthead")
    val (measure, cutout) = rememberBarCutout()
    Box(measure) {
        Column { header() }
        if (opacity > 0 && index.size > 0) {
            val readout = index.masthead(spine.turn.coerceAtMost(index.size - 1))
            val colors = MaterialTheme.colorScheme
            val style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum")
            val start = if (cutout is CutoutLayout.Leading) gutter + cutout.insetDp.dp else gutter
            val end = if (cutout is CutoutLayout.Trailing) gutter + cutout.insetDp.dp else gutter
            Surface(Modifier.matchParentSize().graphicsLayer { alpha = opacity }) {
                Row(Modifier.padding(start = start, end = end), verticalAlignment = Alignment.CenterVertically) {
                    val left = if (cutout is CutoutLayout.Center)
                        Modifier.width((cutout.leftWidthDp - gutter.value - 6f).coerceAtLeast(48f).dp)
                    else Modifier.weight(1f)
                    Column(left) {
                        Text("${readout.position}  ${spine.gear.badge}", style = style, color = colors.primary,
                            fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1)
                        Text(readout.active, style = style, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    if (cutout is CutoutLayout.Center) Spacer(Modifier.width((cutout.gapDp + 12f).dp))
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                        Text(readout.time, style = style, maxLines = 1)
                        Text("Supervision · ${readout.supervision}", style = style, color = colors.secondary)
                        Text("Dead air · ${readout.deadAir}", style = style,
                            color = if (readout.deadAir > 0) colors.error else colors.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

internal fun Modifier.callSpineAccent(spine: SpineState, index: CallSpine, item: Int, color: Color) = drawBehind {
    if (spine.visible && index.stops.getOrNull(spine.turn)?.itemIndex == item) {
        drawRect(color, Offset(-6.dp.toPx(), 0f), Size(2.5.dp.toPx(), size.height))
    }
}

@Composable
internal fun CallSpineOverlay(
    index: CallSpine, list: LazyListState, spine: SpineState, left: Boolean, right: Boolean,
) {
    if ((!left && !right) || index.size < 4 || !(list.canScrollBackward || list.canScrollForward)) return
    SpineOverlay(index, list, spine, left, right,
        rail = { turn, edge -> CallSpineRail(index, spine, turn, edge) },
        dock = { modifier -> CallSpineDock(index, spine, modifier) })
}

@Composable
private fun CallSpineRail(index: CallSpine, spine: SpineState, turn: Int, left: Boolean) {
    val colors = MaterialTheme.colorScheme
    SpineRail(spine, turn, left, colors.error,
        fractionAt = { index.fraction(index.stops[it.coerceAtMost(index.size - 1)].row.startMs) },
        labels = index::labels, snap = index.live) {
        Canvas(Modifier.fillMaxSize()) {
            val x = spineX(size.width, 6.dp.toPx(), left)
            val inset = if (left) 1 else -1
            val tick = inset * (if (spine.visible) 7.dp else 3.dp).toPx()
            fun y(ms: Long) = size.height * index.fraction(ms)
            drawLine(colors.outline.copy(alpha = if (spine.visible) .65f else .25f),
                Offset(x, 0f), Offset(x, size.height), 2.dp.toPx())
            for (gap in index.gaps) {
                if (!gap.kind.dead && !gap.kind.lookup) continue
                val dash = if (gap.kind.lookup) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 2.dp.toPx())) else null
                drawLine(if (gap.kind.dead) colors.error else colors.secondary,
                    Offset(x, y(gap.startMs)), Offset(x, y(gap.endMs)),
                    (if (gap.kind.dead) 2.5.dp else 2.dp).toPx(), pathEffect = dash)
            }
            for (stop in index.stops) {
                val row = stop.row as? CallRow.Entry ?: continue
                val top = y(row.startMs)
                val color = when (row.role) {
                    CallRole.REMOTE -> colors.onSurface
                    CallRole.AGENT -> colors.primary
                    CallRole.DTMF -> colors.secondary
                    else -> {
                        if (spine.visible && stop.supervision) {
                            drawCircle(if (row.role == CallRole.WHISPER) colors.tertiary else colors.secondary,
                                2.dp.toPx(), Offset(x + tick, top))
                        }
                        continue
                    }
                }
                drawLine(color.copy(alpha = if (spine.visible) .9f else .55f),
                    Offset(x, top), Offset(x + tick, top), 1.dp.toPx())
            }
        }
    }
}

@Composable
private fun CallSpineDock(index: CallSpine, spine: SpineState, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    SpineDock(index.size, spine.turn, spine.gear, modifier) { i, step, x ->
        val stop = index.stops[i]
        val length = if (step % 5 == 0) 10.dp else 4.dp
        drawLine(if (step == 0) colors.primary else colors.outline, Offset(x, 0f),
            Offset(x, length.toPx()), 1.5.dp.toPx())
        if (stop.dead) drawErrorCross(colors.error, Offset(x, 7.dp.toPx()), 2.75.dp.toPx(), 1.5.dp.toPx())
        else if (stop.supervision) drawCircle(colors.secondary, 2.5.dp.toPx(), Offset(x, 7.dp.toPx()))
    }
}
