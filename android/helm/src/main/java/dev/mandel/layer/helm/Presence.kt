package dev.mandel.layer.helm

import android.animation.ValueAnimator
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.mandel.layer.helm.call.CallState
import dev.mandel.layer.helm.call.CallSummary
import java.time.ZoneId

/** How a chat stands with the owner. The first that holds is the one shown. */
internal enum class Presence(val spoken: String) {
    NeedsYou("Needs you"),
    Failed("Failed"),
    Running("Running"),
    Unread("Unread"),
    Armed("Scheduled or watching"),
    Idle("Idle");

    /** Its title is set stronger, since there's something here for the owner. */
    val strong get() = this == NeedsYou || this == Failed || this == Unread
}

/** A chat's [presence], and the one line that says why. */
internal data class ChatPresence(val presence: Presence, val summary: String)

private const val QUESTION = "Question · "

/** The first line that says something by itself, not one like "Here's what I found:" when more follows. */
internal fun outcomeLine(text: String): String {
    val lines = text.lineSequence().map(String::trim).filter(String::isNotEmpty)
    return lines.firstOrNull { !it.trimEnd('*', '_', ' ').endsWith(':') } ?: lines.firstOrNull().orEmpty()
}

/**
 * [watches] and [calls] are this chat's own. A chat that's [open] in front of the owner is never unread:
 * what arrives there has been seen.
 */
internal fun chatPresence(
    head: Head, live: ChatLiveState?, run: Run?, jobs: JobList,
    watches: List<WatchView> = emptyList(), calls: List<CallSummary> = emptyList(),
    now: Long = System.currentTimeMillis(), open: Boolean = false,
    zone: ZoneId = ZoneId.systemDefault(), is24Hour: Boolean = false,
): ChatPresence {
    val state = live ?: ChatLiveState()
    val ongoing = calls.filter { it.state != CallState.ENDED }
    val plans = jobs.plans.filter { it.active && it.spec.chatId == head.id }
    val watching = watches.filter { !it.expired && (it.status == WatchStatus.Watching || it.status == WatchStatus.Installing) }
    val presence = when {
        state.needsYou || head.asks -> Presence.NeedsYou
        state.failed -> Presence.Failed
        run != null || state.running || ongoing.isNotEmpty() || state.tasks > 0 -> Presence.Running
        head.unread && !open -> Presence.Unread
        plans.isNotEmpty() || watching.isNotEmpty() -> Presence.Armed
        else -> Presence.Idle
    }
    val summary = when (presence) {
        Presence.NeedsYou -> needLine(head, run, jobs, watches, ongoing)
        Presence.Failed -> jobs.triggers.firstOrNull { it.chat == head.id && it.need == Presence.Failed }?.needDetail
            ?: jobs.issues.firstOrNull { it.source == head.id }?.let { friendlyRoutineReason(it.reason) }
            ?: "Something went wrong"
        Presence.Running -> runningLine(state, run, ongoing, now)
        Presence.Armed -> armedLine(plans, watching, now, zone, is24Hour)
        Presence.Unread, Presence.Idle -> {
            val outcome = outcomeLine(head.summary)
            val served = when (state.previewPorts.size) {
                0 -> null
                1 -> "Live on :${state.previewPorts.single()}"
                else -> "${state.previewPorts.size} live previews"
            }
            listOfNotNull(served, outcome.ifEmpty { null }).joinToString(" · ")
        }
    }
    return ChatPresence(presence, summary)
}

/** In the order of the Deck's [Need]s, so both give the same reason. */
private fun needLine(head: Head, run: Run?, jobs: JobList, watches: List<WatchView>, calls: List<CallSummary>): String {
    fun trigger(state: TriggerState) = jobs.triggers.firstOrNull { it.chat == head.id && it.state == state }?.needDetail
    return calls.firstOrNull { it.state == CallState.AWAITING_OWNER }?.let { "Approve call · ${it.displayLabel}" }
        ?: run?.takeIf { it.ownership.awaitsOwner }?.ownerStatus
        ?: head.takeIf { it.asks }?.summary?.removePrefix(QUESTION)?.ifBlank { "Question for you" }
        ?: trigger(TriggerState.NeedsOwner)
        ?: jobs.pending.firstOrNull { it.plan.source == head.id }?.let { "Review routine · ${it.plan.spec.name}" }
        ?: watches.firstOrNull { it.pending > 0 }?.let { "${it.purpose} · Update ready" }
        ?: trigger(TriggerState.Unresolved)
        ?: watches.firstOrNull { it.renewable }?.watchFact()?.renewDetail()
        ?: HANDOFF_DETAIL // only a worker's screen is left
}

private fun runningLine(state: ChatLiveState, run: Run?, calls: List<CallSummary>, now: Long): String {
    val call = calls.firstOrNull()
    val agents = state.workingAgents + state.queuedAgents
    val (step, since) = when {
        call != null -> "On call · ${call.displayLabel}" to call.connectedAt
        run != null -> run.ownerStatus to run.startedAt
        agents > 0 -> "${pluralize(agents, "agent")} working" to null
        state.running -> "Working" to null
        else -> "${pluralize(state.tasks, "task")} running" to null
    }
    return listOfNotNull(step, since?.let { compactElapsed(it, now) }).joinToString(" · ")
}

private fun armedLine(plans: List<Plan>, watches: List<WatchView>, now: Long, zone: ZoneId, is24Hour: Boolean): String {
    if (watches.size > 1) return "${watches.size} watches"
    watches.singleOrNull()?.let { watch ->
        return if (watch.waiting(now)) watch.watchWindow(now, is24Hour, zone).orEmpty()
        else if (watch.on is WatchTrigger.Timer) "Check back at ${formatHumanTime(watch.due ?: watch.on.due, now, zone, is24Hour)}"
        else "Watching ${watch.purpose}"
    }
    val next = plans.filter { it.wakeable }.mapNotNull { plan ->
        (if (plan.spec.phased) plan.timeoutAt else plan.next.takeIf { plan.notification == null })?.takeIf { it > 0 }
    }.minOrNull()
    return if (next != null) "Next ${formatHumanTime(next, now, zone, is24Hour)}" else shortRoutineCadence(plans, is24Hour)
}

/** The color of a row's second line. */
internal val Presence.metaColor: Color
    @Composable @ReadOnlyComposable get() = when (this) {
        Presence.NeedsYou -> HelmTheme.signals.attention
        Presence.Failed -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

/** Crisp X glyph for errors so failed states are distinct by shape as well as color. */
internal fun DrawScope.drawErrorCross(color: Color, center: Offset, radius: Float, strokeWidth: Float) {
    drawLine(color, Offset(center.x - radius, center.y - radius), Offset(center.x + radius, center.y + radius), strokeWidth, StrokeCap.Round)
    drawLine(color, Offset(center.x + radius, center.y - radius), Offset(center.x - radius, center.y + radius), strokeWidth, StrokeCap.Round)
}

/** The one mark of a row, always in the same 20 dp slot. It says nothing itself; the row speaks [Presence.spoken]. */
@Composable
internal fun PresenceMark(presence: Presence, modifier: Modifier = Modifier) {
    val slot = modifier.size(20.dp)
    if (presence == Presence.Running) return Wheel(slot)
    val color = when (presence) {
        Presence.NeedsYou -> HelmTheme.signals.attention
        Presence.Failed -> MaterialTheme.colorScheme.error
        Presence.Unread -> MaterialTheme.colorScheme.primary
        else -> HelmTheme.signals.ink3
    }
    Canvas(slot) {
        when (presence) {
            Presence.NeedsYou, Presence.Unread -> drawCircle(color, 4.dp.toPx())
            Presence.Failed -> drawErrorCross(color, center, 4.dp.toPx(), 1.75.dp.toPx())
            Presence.Armed -> {
                val stroke = 1.5.dp.toPx()
                drawCircle(color, 4.dp.toPx() - stroke / 2, style = Stroke(stroke))
            }
            Presence.Running, Presence.Idle -> Unit
        }
    }
}

private const val TURN_MS = 1600L

/** Only drawing reads the angle, so turning it never recomposes. All wheels turn together, by the frame clock. */
@Composable
private fun Wheel(modifier: Modifier) {
    val color = HelmTheme.signals.running
    val angle = remember { mutableFloatStateOf(0f) }
    var still by remember { mutableStateOf(!ValueAnimator.areAnimatorsEnabled()) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // The setting can only have changed while the owner was elsewhere.
            still = !ValueAnimator.areAnimatorsEnabled()
            while (!still) withInfiniteAnimationFrameMillis { angle.floatValue = it % TURN_MS * 360f / TURN_MS }
        }
    }
    Canvas(modifier) {
        if (still) wheel(color, 0f, 270f) else wheel(color, angle.floatValue, 90f)
    }
}

private fun DrawScope.wheel(color: Color, angle: Float, sweep: Float) {
    val stroke = 2.dp.toPx()
    val side = 12.dp.toPx() - stroke
    val at = center - Offset(side / 2, side / 2)
    drawCircle(color, side / 2, alpha = .25f, style = Stroke(stroke))
    drawArc(color, angle - 90f, sweep, useCenter = false, topLeft = at, size = Size(side, side),
        style = Stroke(stroke, cap = StrokeCap.Round))
}
