package dev.mandel.layer.pods.ui

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.mandel.layer.pods.model.PodsController
import dev.mandel.layer.pods.model.QueueOrder
import dev.mandel.layer.pods.model.QueuedEpisode
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How long "Queue cleared · Undo" stays. */
private const val CLEAR_UNDO_MS = 6_000L

/** Rows making room, and a dropped row settling (docs/VISUAL_LANGUAGE.md §5). */
private const val SHIFT_MS = 160

/** The player's Up Next row: what's queued, whether it's open, and what Clear just took away. */
@Stable
internal class UpNextState(queue: State<List<QueuedEpisode>>) {
    val queue by queue
    var open by mutableStateOf(false)
    var cleared by mutableStateOf<List<QueuedEpisode>?>(null)
    val visible: Boolean get() = queue.isNotEmpty() || cleared != null
}

@Composable
internal fun rememberUpNextState(c: PodsController): UpNextState {
    val queue = c.queueState.collectAsState()
    val s = remember { UpNextState(queue) }
    LaunchedEffect(s.cleared) {
        if (s.cleared == null) return@LaunchedEffect
        delay(CLEAR_UNDO_MS)
        s.cleared = null
    }
    val empty = s.queue.isEmpty()
    LaunchedEffect(empty) { if (!empty) s.cleared = null }
    return s
}

/**
 * One quiet row under the player's chips, there only while something is queued. It opens in place,
 * like the chapters. Clear offers Undo right here, because a snackbar would sit behind the sheet.
 */
@Composable
internal fun UpNext(a: Actions, s: UpNextState) = Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
    val queue = s.queue
    if (queue.isEmpty()) {
        s.cleared?.let { saved ->
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 24.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Queue cleared", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { a.tick(); s.cleared = null; a.c.restoreQueue(saved) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Undo") }
            }
        }
        return@Column
    }
    UpNextHeader(a, s, queue)
    if (s.open) UpNextList(a, queue)
}

@Composable
private fun UpNextHeader(a: Actions, s: UpNextState, queue: List<QueuedEpisode>) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val summary = Fmt.upNextSummary(queue.first().episode.title, queue.size)
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                .clickable(role = Role.Button, onClickLabel = if (s.open) "Hide queue" else "Show queue") { a.tick(); s.open = !s.open }
                .semantics(mergeDescendants = true) {
                    contentDescription = summary
                    stateDescription = if (s.open) "Expanded" else "Collapsed"
                }
                .heightIn(min = 48.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PodsIcon(PodsIcons.QueueMusic, null, Modifier.size(20.dp), tint = quiet)
            Spacer(Modifier.width(12.dp))
            Row(Modifier.weight(1f)) {
                // Open, the list below already says what's next.
                Text(
                    if (s.open) "Up next" else Fmt.upNextLead(queue.first().episode.title), style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                )
                Text(" · ${Fmt.count(queue.size)}", style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"), color = quiet, maxLines = 1)
            }
            Spacer(Modifier.width(8.dp))
            PodsIcon(if (s.open) PodsIcons.ExpandLess else PodsIcons.ExpandMore, null, Modifier.size(20.dp), tint = quiet)
        }
        if (s.open) TextButton(onClick = { a.tick(); s.cleared = a.c.clearQueue() }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Clear", color = quiet)
        }
    }
}

/**
 * The row under the finger. The list itself doesn't change until the drop; until then rows only
 * move in the draw phase, so the gesture never loses its node and nothing recomposes per frame.
 */
@Stable
private class QueueDrag {
    /** The row being dragged, or settling into its slot after the drop. */
    var id by mutableStateOf<String?>(null)
    var held by mutableStateOf(false)
    var target by mutableIntStateOf(-1)
    var offset by mutableFloatStateOf(0f)
    val heights = mutableStateMapOf<String, Int>()
    var settle: Job? = null
}

@Composable
private fun UpNextList(a: Actions, queue: List<QueuedEpisode>) {
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val drag = remember { QueueDrag() }
    // The dropped order, for the frame before the controller's own copy of it arrives.
    var dropped by remember(queue) { mutableStateOf<List<String>?>(null) }
    val shown = dropped?.let { ids -> QueueOrder.reorder(queue, ids) { it.episode.mediaId } } ?: queue
    val ids = shown.map { it.episode.mediaId }
    val currentIds by rememberUpdatedState(ids)

    fun heights() = currentIds.map { drag.heights[it] ?: 0 }
    fun tick() = view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    fun commit(order: List<String>) {
        if (order == currentIds) return
        dropped = order
        a.c.reorderQueue(order)
    }
    fun lift(id: String) {
        drag.settle?.cancel()
        drag.id = id
        drag.target = currentIds.indexOf(id)
        drag.offset = 0f
        drag.held = true
        tick()
    }
    fun dragBy(dy: Float) {
        val from = currentIds.indexOf(drag.id)
        if (from < 0) return // It started playing, or was removed, mid-drag.
        val h = heights()
        val top = QueueOrder.slotOffset(h, from, 0).toFloat()
        val bottom = QueueOrder.slotOffset(h, from, h.lastIndex).toFloat()
        drag.offset = (drag.offset + dy).coerceIn(top, bottom)
        val target = QueueOrder.dragTarget(h, from, drag.offset)
        if (target != drag.target) { drag.target = target; tick() }
    }
    fun drop(keep: Boolean) {
        val from = currentIds.indexOf(drag.id)
        val to = if (keep && from >= 0) drag.target.coerceIn(currentIds.indices) else from
        if (from >= 0 && to != from) {
            // Same frame: the row takes its new slot and keeps its place under the finger, then settles.
            drag.offset -= QueueOrder.slotOffset(heights(), from, to)
            commit(QueueOrder.move(currentIds, from, to))
        }
        drag.held = false
        drag.settle = scope.launch {
            animate(drag.offset, 0f, animationSpec = tween(SHIFT_MS)) { v, _ -> drag.offset = v }
            drag.id = null
        }
    }

    val latestLift by rememberUpdatedState({ targetId: String -> lift(targetId) })
    val latestDragBy by rememberUpdatedState({ dy: Float -> dragBy(dy) })
    val latestDrop by rememberUpdatedState({ keep: Boolean -> drop(keep) })

    Column(Modifier.fillMaxWidth()) {
        shown.forEachIndexed { index, item ->
            val id = item.episode.mediaId
            key(id) {
                val from = if (drag.held) ids.indexOf(drag.id) else -1
                val slot = when {
                    from < 0 || index == from -> index
                    index in (from + 1)..drag.target -> index - 1
                    index in drag.target until from -> index + 1
                    else -> index
                }
                val room = (slot - index) * (drag.heights[drag.id] ?: 0).toFloat()
                val shift = remember { Animatable(0f) }
                LaunchedEffect(room, drag.held) { if (drag.held) shift.animateTo(room, tween(SHIFT_MS)) else shift.snapTo(0f) }
                val lifted = drag.id == id
                QueueRow(
                    a, item, lifted = lifted && drag.held,
                    modifier = Modifier.zIndex(if (lifted) 1f else 0f)
                        .onSizeChanged { drag.heights[id] = it.height }
                        .graphicsLayer {
                            translationY = when {
                                drag.id == id -> drag.offset
                                drag.held -> shift.value
                                else -> 0f
                            }
                        },
                    handle = Modifier
                        .semantics {
                            contentDescription = "Reorder ${item.episode.title}"
                            // Dragging isn't possible with a screen reader on; these show nothing on screen.
                            customActions = listOfNotNull(
                                if (index > 0) CustomAccessibilityAction("Move up") { commit(QueueOrder.move(currentIds, index, index - 1)); true } else null,
                                if (index < ids.lastIndex) CustomAccessibilityAction("Move down") { commit(QueueOrder.move(currentIds, index, index + 1)); true } else null,
                            )
                        }
                        .pointerInput(id) {
                            awaitEachGesture {
                                val down = awaitFirstDown()
                                // One finger at a time: a second handle can't take over a drag in progress.
                                if (drag.held) return@awaitEachGesture
                                // Everything from the first touch on is ours, so neither the list nor the sheet scrolls away with it.
                                down.consume()
                                latestLift(id)
                                var finished = false
                                try {
                                    finished = drag(down.id) { change ->
                                        latestDragBy(change.positionChange().y)
                                        change.consume()
                                    }
                                } finally {
                                    latestDrop(finished)
                                }
                            }
                        },
                )
            }
        }
    }
}

/** Grip, art, title over show and length, then play now and remove. The rest of the row opens the episode page. */
@Composable
private fun QueueRow(a: Actions, item: QueuedEpisode, lifted: Boolean, modifier: Modifier, handle: Modifier) {
    val ep = item.episode
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        modifier.fillMaxWidth().padding(horizontal = 8.dp),
        shape = RoundedCornerShape(12.dp),
        color = if (lifted) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shadowElevation = if (lifted) 4.dp else 0.dp,
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(handle.size(48.dp), contentAlignment = Alignment.Center) {
                PodsIcon(PodsIcons.DragHandle, null, Modifier.size(20.dp), tint = quiet)
            }
            Row(
                Modifier.weight(1f).clip(RoundedCornerShape(8.dp))
                    .clickable(onClickLabel = "Open episode") { a.openEpisode(ep) }
                    .heightIn(min = 60.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Artwork(ep.imageUrl, item.feed.title, Modifier.size(40.dp), fallbackUrl = item.feed.imageUrl)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        ep.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        Fmt.queuedSubtitle(ep, item.feed.title), style = MaterialTheme.typography.bodySmall, color = quiet,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconButton(onClick = { a.play(ep) }, modifier = Modifier.size(48.dp)) {
                PodsIcon(PodsIcons.PlayArrow, "Play ${ep.title}", Modifier.size(22.dp), tint = quiet)
            }
            IconButton(onClick = { a.tick(); a.c.removeFromQueue(ep.feedId, ep.id) }, modifier = Modifier.size(48.dp)) {
                PodsIcon(PodsIcons.Close, "Remove ${ep.title} from queue", Modifier.size(18.dp), tint = quiet)
            }
        }
    }
}
