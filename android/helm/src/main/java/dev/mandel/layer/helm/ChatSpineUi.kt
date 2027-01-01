package dev.mandel.layer.helm

import android.os.SystemClock
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mandel.layer.design.LayerMotion
import dev.mandel.layer.design.LocalLayerSignals
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.abs

internal class SpineState {
    var leftEdge by mutableStateOf(false)
    var armed by mutableStateOf(false)
    var visible by mutableStateOf(false)
    var turn by mutableIntStateOf(0)
    var origin by mutableIntStateOf(0)
    var gear by mutableStateOf(SpineGear.FULL)
    var guides by mutableStateOf(false)
    /** Where the thumb is drawn, while there's one, so that a finger finds it where it's seen. */
    var thumb: State<Float>? = null
    val targets = MutableSharedFlow<Int>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    fun onLeft(allowLeft: Boolean, allowRight: Boolean) = when {
        !allowRight -> true
        !allowLeft -> false
        visible -> leftEdge
        else -> false
    }
}

@Composable
internal fun rememberSpineState(list: LazyListState): SpineState {
    val spine = remember(list) { SpineState() }
    LaunchedEffect(spine) {
        spine.targets.collectLatest { entry ->
            if (entry < 0) list.stopScroll() else list.scrollToItem(entry)
        }
    }
    LaunchedEffect(spine, spine.armed, spine.visible) {
        if (!spine.armed && spine.visible) {
            delay(350)
            if (!spine.armed) {
                spine.visible = false
                spine.leftEdge = false
            }
        }
    }
    return spine
}

@Composable
internal fun SpineHeader(
    spine: SpineState, index: ChatSpine, is24Hour: Boolean, gutter: Dp, header: @Composable () -> Unit,
) {
    // The original header alone determines the measured height, including worker subtitles.
    val opacity by animateFloatAsState(if (spine.visible) 1f else 0f, tween(if (spine.visible) LayerMotion.Quick else LayerMotion.Standard), label = "Masthead")
    val (measure, cutout) = rememberBarCutout()
    Box(measure) {
        header()
        if (opacity > 0f && index.turns.isNotEmpty()) {
            val i = spine.turn.coerceAtMost(index.turns.lastIndex)
            val t = index.turns[i]
            val readout = remember(index, i, is24Hour) { index.masthead(i, is24Hour) }
            val colors = MaterialTheme.colorScheme
            val dim = LocalLayerSignals.current.ink3
            val style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum", fontSize = 11.sp)
            Surface(Modifier.matchParentSize().graphicsLayer { alpha = opacity }) {
                when (cutout) {
                    is CutoutLayout.Center -> Row(
                        Modifier.fillMaxSize().padding(horizontal = gutter),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.width((cutout.leftWidthDp - gutter.value - 6f).coerceAtLeast(48f).dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(readout.position, style = style, maxLines = 1, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = colors.primary)
                                if (spine.gear != SpineGear.FULL) {
                                    Text(spine.gear.badge, Modifier.padding(start = 6.dp), style = style, color = colors.primary)
                                }
                            }
                            Text(readout.era, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                color = if (index.eras > 1) colors.onSurfaceVariant else dim, style = style)
                        }
                        Spacer(Modifier.width((cutout.gapDp + 12f).dp))
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                            Text(readout.time, style = style, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(readout.tools, maxLines = 1, color = if (t.tools > 0) colors.onSurface else dim, style = style)
                                Text(readout.errors, maxLines = 1, color = if (t.errors > 0) colors.error else dim, style = style)
                            }
                        }
                    }
                    else -> {
                        val startPad = if (cutout is CutoutLayout.Leading) gutter + (cutout.insetDp + 4f).dp else gutter
                        val endPad = if (cutout is CutoutLayout.Trailing) gutter + (cutout.insetDp + 4f).dp else gutter
                        Column(Modifier.padding(start = startPad, end = endPad), verticalArrangement = Arrangement.Center) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(readout.position, style = style, maxLines = 1, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = colors.primary)
                                if (spine.gear != SpineGear.FULL) {
                                    Text(spine.gear.badge, Modifier.padding(start = 8.dp), style = style, color = colors.primary)
                                }
                                Spacer(Modifier.weight(1f))
                                Text(readout.time, style = style, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(readout.era, maxLines = 1, color = if (index.eras > 1) colors.onSurfaceVariant else dim, style = style)
                                Text(readout.tools, maxLines = 1, color = if (t.tools > 0) colors.onSurface else dim, style = style)
                                Text(readout.errors, maxLines = 1, color = if (t.errors > 0) colors.error else dim, style = style)
                                readout.routine?.let {
                                    Text(it, color = colors.tertiary, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun Modifier.spineAccent(spine: SpineState, index: ChatSpine, entry: Int, accent: Color) = drawBehind {
    if (!spine.visible) return@drawBehind
    val start = index.turns.getOrNull(spine.turn)?.start ?: return@drawBehind
    val end = index.turns.getOrNull(spine.turn + 1)?.start ?: Int.MAX_VALUE
    if (entry in start until end) {
        drawRect(accent, Offset(-6.dp.toPx(), 0f), Size(2.5.dp.toPx(), size.height))
    }
}

@Composable
internal fun SpineOverlay(
    index: ChatSpine, list: LazyListState, spine: SpineState, allowLeft: Boolean = true, allowRight: Boolean = true,
) {
    if ((!allowLeft && !allowRight) || index.turns.size < 4 || !(list.canScrollBackward || list.canScrollForward)) return
    SpineOverlay(index, list, spine, allowLeft, allowRight,
        rail = { turn, left -> SpineRail(index, spine, turn, left) },
        dock = { modifier -> SpineDock(index, spine.turn, spine.gear, modifier) })
}

/** Only draws. What holds it and the list has the [spineGestures]. */
@Composable
internal fun SpineOverlay(
    index: SpineIndex, list: LazyListState, spine: SpineState, allowLeft: Boolean, allowRight: Boolean,
    rail: @Composable (Int, Boolean) -> Unit, dock: @Composable (Modifier) -> Unit,
) {
    val railLeft = spine.onLeft(allowLeft, allowRight)
    val current by remember(index, list, spine) {
        derivedStateOf { if (spine.visible) spine.turn else index.turnAt(list.firstVisibleItemIndex) }
    }
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize()) {
        if (spine.armed && spine.guides) {
            Canvas(Modifier.matchParentSize()) {
                for (lane in listOf(48.dp, 112.dp)) {
                    val x = spineX(size.width, (6.dp + lane).toPx(), railLeft)
                    drawLine(colors.primary.copy(alpha = .18f), Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                }
            }
        }
        if (spine.armed && spine.gear != SpineGear.FULL) {
            dock(Modifier.align(Alignment.BottomCenter))
        }
        rail(current, railLeft)
    }
}

/**
 * Scrubs from the thumb at once, or from the empty [gutter] once held there. It goes on what holds both the list
 * and [SpineOverlay], and takes nothing from the list until it has begun, so what's written stays the list's to touch.
 */
@Composable
internal fun Modifier.spineGestures(
    index: SpineIndex, list: LazyListState, spine: SpineState, gutter: Dp,
    allowLeft: Boolean, allowRight: Boolean, onArm: () -> Unit,
): Modifier {
    val view = LocalView.current
    val latestIndex by rememberUpdatedState(index)
    val margin by rememberUpdatedState(gutter)
    val left by rememberUpdatedState(allowLeft)
    val right by rememberUpdatedState(allowRight)
    val arm by rememberUpdatedState(onArm)
    return pointerInput(spine, list, view) {
        val slop = viewConfiguration.touchSlop
        val scale = density
        var lastTick = -28L
        fun haptic(code: Int) { view.performHapticFeedback(code) }
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val thumb = spine.thumb ?: return@awaitEachGesture
            if (spine.armed) return@awaitEachGesture
            val width = size.width
            val leftEdge = down.position.x < width / 2f
            var pos = down.position
            var movedAt = down.uptimeMillis
            when (spinePress(pos.x / scale, pos.y / scale, width / scale, size.height / scale, margin.value,
                thumb.value, spine.onLeft(left, right), left, right)) {
                SpinePress.Content -> return@awaitEachGesture
                SpinePress.Thumb -> down.consume()
                SpinePress.Gutter -> {
                    val deadline = SystemClock.uptimeMillis() + 260L
                    // AwaitPointerEventScope's timeout also fires when the finger is completely still.
                    while (true) {
                        val wait = deadline - SystemClock.uptimeMillis()
                        if (wait <= 0) break
                        val event = withTimeoutOrNull(wait) { awaitPointerEvent(PointerEventPass.Initial) } ?: break
                        val change = event.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                        if (spine.armed || !change.pressed || event.changes.size > 1) return@awaitEachGesture
                        pos = change.position
                        movedAt = change.uptimeMillis
                        if (spineStrayed(pos.x - down.position.x, pos.y - down.position.y, slop)) return@awaitEachGesture
                        // A list caught in mid-fling follows the finger from the start.
                        val after = awaitPointerEvent(PointerEventPass.Final).changes.firstOrNull { it.id == down.id }
                        if (after == null || after.isConsumed) return@awaitEachGesture
                    }
                }
            }

            // Freeze the map for this grab. Streaming text must not restart pointer input.
            val map = latestIndex
            if (spine.armed || spine.thumb == null || map.size == 0) return@awaitEachGesture
            val viewport = size.height / scale
            val origin = if (spine.visible) spine.turn.coerceAtMost(map.size - 1)
                else map.turnAt(list.firstVisibleItemIndex)
            val drag = SpineDrag(map, origin, height = (viewport - 2 * SPINE_PAD).coerceAtLeast(1f), y = pos.y / scale, top = SPINE_PAD)
            arm()
            spine.targets.tryEmit(-1) // Stop any fling without aligning the grabbed row.
            spine.origin = origin
            spine.turn = origin
            spine.gear = SpineGear.FULL
            spine.leftEdge = leftEdge
            spine.armed = true
            spine.visible = true
            haptic(HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE)
            var edge = 0
            var advanceAt = 0L
            var lifted = false
            try {
                while (true) {
                    val wait = advanceAt - SystemClock.uptimeMillis()
                    val event = when {
                        edge == 0 -> awaitPointerEvent(PointerEventPass.Initial)
                        wait <= 0 -> null
                        else -> withTimeoutOrNull(wait) { awaitPointerEvent(PointerEventPass.Initial) }
                    }
                    event?.changes?.forEach { it.consume() }
                    if (event != null && event.changes.none { it.pressed }) {
                        lifted = true
                        break
                    }
                    // The height changes as the bars around it come and go. Another width is another layout.
                    if (spine.thumb == null || size.width != width || size.height == 0) break
                    val now = SystemClock.uptimeMillis()
                    val wasLocked = drag.locked
                    if (event == null) {
                        drag.advance(edge, pos.y / scale)
                        edge = drag.edge(pos.y / scale, viewport)
                        advanceAt = now + 250L
                    } else {
                        // A second finger ends it.
                        val change = event.changes.singleOrNull()?.takeIf { it.id == down.id } ?: break
                        val elapsed = (change.uptimeMillis - movedAt).coerceAtLeast(1L)
                        val speed = abs(change.position.y - pos.y) / scale * 1000f / elapsed
                        movedAt = change.uptimeMillis
                        pos = change.position
                        val pull = spinePull(down.position.x, pos.x, scale, leftEdge)
                        drag.move(pos.y / scale, pull, speed)
                        spine.guides = pull > 12f || drag.gear != SpineGear.FULL
                        val direction = drag.edge(pos.y / scale, viewport)
                        if (direction != edge) advanceAt = now + 250L
                        edge = direction
                    }
                    val old = spine.turn
                    if (drag.gear != spine.gear || drag.locked && !wasLocked || map.contextChange(old, drag.turn)) {
                        haptic(HapticFeedbackConstants.CONTEXT_CLICK)
                    } else if (old != drag.turn && now - lastTick >= 28L) {
                        lastTick = now
                        haptic(if (abs(old - drag.turn) > 1) HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
                            else HapticFeedbackConstants.SEGMENT_TICK)
                    }
                    spine.gear = drag.gear
                    if (old != drag.turn) {
                        spine.turn = drag.turn
                        spine.targets.tryEmit(map.entryAt(drag.turn))
                    }
                }
            } finally {
                spine.armed = false
                spine.guides = false
                haptic(HapticFeedbackConstants.GESTURE_END)
            }
            // What's left of a touch that was cut short isn't a scroll or a tap either.
            while (!lifted) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
                lifted = event.changes.none { it.pressed }
            }
        }
    }
}

@Composable
private fun SpineRail(index: ChatSpine, spine: SpineState, turn: Int, leftEdge: Boolean) {
    SpineRail(spine, turn, leftEdge, MaterialTheme.colorScheme.primary,
        fractionAt = { it.coerceAtMost(index.turns.lastIndex).toFloat() / index.turns.lastIndex },
        labels = index::labels) { SpineMap(index, spine.visible, leftEdge) }
}

@Composable
internal fun SpineRail(
    spine: SpineState, turn: Int, leftEdge: Boolean, highlight: Color,
    fractionAt: (Int) -> Float, labels: (Float, Float) -> List<SpineLabel>, snap: Boolean = false,
    map: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val muted = colors.onSurfaceVariant
    val accent = colors.primary
    val active = spine.visible
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 14.sp)
    val fraction = animateFloatAsState(
        fractionAt(turn),
        tween(if (snap || spine.armed) 0 else LayerMotion.Standard), label = "Spine thumb",
    )
    DisposableEffect(spine, fraction) {
        spine.thumb = fraction
        onDispose { spine.thumb = null }
    }
    Box(Modifier.fillMaxSize().padding(vertical = SPINE_PAD.dp)) {
        map()
        if (active) {
            Box(Modifier.matchParentSize().drawWithCache {
                val placed = labels(size.height / density, maxOf(20f, 16f * fontScale)).map { label ->
                    val text = measurer.measure(label.text, style.copy(color = if (label.highlighted) highlight else muted))
                    val x = if (leftEdge) 28.dp.toPx() else size.width - 28.dp.toPx() - text.size.width
                    val point = Offset(x, label.y * density - text.size.height / 2f)
                    text to point
                }
                onDrawBehind {
                    for ((text, point) in placed) {
                        drawRoundRect(colors.surface.copy(alpha = .94f), point - Offset(3.dp.toPx(), 0f),
                            Size(text.size.width + 6.dp.toPx(), text.size.height.toFloat()), CornerRadius(4.dp.toPx()))
                        drawText(text, topLeft = point)
                    }
                }
            })
        }
        Canvas(Modifier.matchParentSize()) {
            val x = spineX(size.width, 6.dp.toPx(), leftEdge)
            val w = if (active) 7.dp.toPx() else 4.dp.toPx()
            val h = if (active) 32.dp.toPx() else 24.dp.toPx()
            drawRoundRect(if (active) accent else muted.copy(alpha = .48f),
                Offset(x - w / 2, fraction.value * size.height - h / 2), Size(w, h), CornerRadius(w / 2))
            if (active) {
                val origin = Offset(x, size.height * fractionAt(spine.origin))
                drawCircle(colors.surface, 4.dp.toPx(), origin)
                drawCircle(accent, 4.dp.toPx(), origin, style = Stroke(1.5.dp.toPx()))
            }
        }
    }
}

@Composable
private fun SpineMap(index: ChatSpine, active: Boolean, leftEdge: Boolean) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize().drawWithCache {
        val x = spineX(size.width, 6.dp.toPx(), leftEdge)
        val inward = if (leftEdge) 1f else -1f
        val buckets = index.buckets(size.height / density)
        val muted = colors.onSurfaceVariant
        onDrawBehind {
            drawLine(muted.copy(alpha = if (active) .75f else .25f), Offset(x, 0f), Offset(x, size.height), 2.dp.toPx())
            for (b in buckets) {
                val y = b.y * density
                if (active && b.tools >= 4) {
                    val len = (3 + b.tools.coerceAtMost(10)).dp.toPx()
                    drawLine(muted.copy(alpha = .65f), Offset(x, y), Offset(x + inward * len, y), 1.dp.toPx())
                }
                if (b.era) drawLine(colors.primary.copy(alpha = if (active) .95f else .48f),
                    Offset(x + inward * 10.dp.toPx(), y), Offset(x - inward * 4.dp.toPx(), y), 2.dp.toPx())
                if (active && b.routine) drawCircle(colors.tertiary, 2.dp.toPx(), Offset(x + inward * 13.dp.toPx(), y))
                if (b.error) drawErrorCross(colors.error, Offset(x + inward * 7.dp.toPx(), y), 2.75.dp.toPx(), 1.5.dp.toPx())
            }
        }
    })
}

@Composable
private fun SpineDock(index: ChatSpine, turn: Int, gear: SpineGear, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    SpineDock(index.size, turn, gear, modifier) { i, step, x ->
        val t = index.turns[i]
        val length = when {
            t.eraStart -> 14.dp
            step % 5 == 0 -> 10.dp
            t.tools >= 4 -> 7.dp
            else -> 4.dp
        }
        drawLine(if (step == 0 || t.eraStart) colors.primary else colors.outline,
            Offset(x, 0f), Offset(x, length.toPx()), 1.5.dp.toPx())
        if (t.errors > 0) {
            drawErrorCross(colors.error, Offset(x, 7.dp.toPx()), 2.75.dp.toPx(), 1.5.dp.toPx())
        } else if (t.routine != null) {
            drawCircle(colors.tertiary, 2.5.dp.toPx(), Offset(x, 7.dp.toPx()))
        }
    }
}

@Composable
internal fun SpineDock(
    count: Int, turn: Int, gear: SpineGear, modifier: Modifier,
    tick: androidx.compose.ui.graphics.drawscope.DrawScope.(Int, Int, Float) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth().height(56.dp).background(colors.surfaceContainerHigh).padding(horizontal = 26.dp),
        verticalArrangement = Arrangement.Center) {
        Text("${gear.badge}     ${turn + 1} / ${count}", color = colors.primary,
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"))
        Canvas(Modifier.fillMaxWidth().height(26.dp)) {
            for (step in -10..10) {
                if (turn + step in 0 until count) tick(turn + step, step, size.width * (step + 10) / 20)
            }
            val mid = center.x
            val marker = Path().apply {
                moveTo(mid, 15.dp.toPx())
                lineTo(mid - 5.dp.toPx(), 22.dp.toPx())
                lineTo(mid + 5.dp.toPx(), 22.dp.toPx())
                close()
            }
            drawPath(marker, colors.primary)
        }
    }
}
