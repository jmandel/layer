package dev.mandel.layer.helm

import dev.mandel.layer.helm.web.BrowserTabSummary
import java.time.ZoneId

internal sealed interface ActivityDetail {
    data object All : ActivityDetail
    data object Plan : ActivityDetail
    data object Watches : ActivityDetail
}

/** In the order they're shown where nothing else sets them apart. */
internal enum class ActivityKind { Call, Alert, Browser, Screen, Board, Tasks, Watch, Plan }

/** One thing going on in a chat. [presence] is Idle when it's only there to look back at. */
internal data class ActivitySegment(
    val kind: ActivityKind,
    val description: String,
    val full: String,
    val presence: Presence,
    val selected: Boolean = false,
    /** What there's to say about it where there's room. */
    val detail: String? = null,
    val wait: Wait? = null,
    /** Short label used when multiple activity pills share the bottom bar. */
    val compact: String = full,
)

/**
 * The widths of the leading activity pills to show side-by-side in [availableWidthDp], widest trimmed first and none
 * trimmed below [floorDp]. Any left out have room kept for a `+N` pill. There's always at least one.
 */
internal fun fitActivityPills(
    availableWidthDp: Float,
    itemWidthsDp: List<Float>,
    gapDp: Float,
    overflowWidthDp: Float,
    floorDp: Float,
): List<Float> {
    fun room(count: Int) =
        availableWidthDp - gapDp * (count - 1) - if (count < itemWidthsDp.size) gapDp + overflowWidthDp else 0f
    val count = (itemWidthsDp.size downTo 2).firstOrNull { n ->
        itemWidthsDp.take(n).map { minOf(it, floorDp) }.sum() <= room(n)
    } ?: 1
    val shown = itemWidthsDp.take(count)
    // Narrow pills leave what they don't need to the wider ones, which share it evenly.
    var left = room(count).coerceAtLeast(0f)
    var cap = Float.MAX_VALUE
    shown.sorted().forEachIndexed { i, width ->
        val share = left / (shown.size - i)
        if (width > share) cap = minOf(cap, share)
        left -= minOf(width, share)
    }
    return shown.map { minOf(it, cap) }
}

/** The time between two checks. */
internal data class Wait(val from: Long, val until: Long) {
    fun left(now: Long): Float = if (until <= from) 0f else ((until - now).toFloat() / (until - from)).coerceIn(0f, 1f)
}

/**
 * A call under way can't wait, and one to approve is next. Then what went wrong, what waits for the owner, what's
 * moving, and what will move.
 */
private val ActivitySegment.rank get() = when {
    kind == ActivityKind.Call && presence == Presence.Running -> 0
    kind == ActivityKind.Call && presence == Presence.NeedsYou -> 1
    presence == Presence.Failed -> 2
    presence == Presence.NeedsYou -> 3
    else -> presence.ordinal + 2
}

/** Why a watch stopped, or can't go on by itself. */
internal data class WatchNotice(val message: String, val kind: Kind) {
    enum class Kind(val label: String) {
        /** The watch is gone. Only a new one can take its place. */
        Ended("Watch stopped"),
        Interrupted("Watch answer interrupted"),
        Held("Update ready"),
    }
    fun segment() = ActivitySegment(ActivityKind.Alert, "${kind.label}. $message", kind.label,
        if (kind == Kind.Held) Presence.NeedsYou else Presence.Failed, detail = message)
}

internal val WatchView.canPreview get() = on == WatchTrigger.Screen && display != null && !expired
internal val WatchView.canAccelerate get() = mode == WatchMode.Coasting && status == WatchStatus.Watching

/** Null unless it checks at intervals. */
internal val WatchView.wait: Wait? get() {
    if (on !is WatchTrigger.Poll || status != WatchStatus.Watching) return null
    val period = if (mode == WatchMode.Live) on.seconds * 1000L else 900_000L
    val until = (if (mode == WatchMode.Live && failures == 0) lastChecked?.plus(period) else null) ?: due ?: return null
    return Wait(until - period, until)
}

internal fun WatchView.watchSegment(now: Long = System.currentTimeMillis(), is24Hour: Boolean = false,
    zone: ZoneId = ZoneId.systemDefault()): ActivitySegment {
    val label = when {
        pending > 0 -> "Update ready"
        renewable -> "Watch expired · Renew"
        status == WatchStatus.Installing -> "Starting…"
        checking -> "Checking…"
        mode == WatchMode.Live -> "$purpose · every ${on.everySeconds}s"
        mode == WatchMode.Coasting -> "$purpose · ~15m"
        on is WatchTrigger.Timer -> "Check back at ${formatHumanTime(due ?: on.due, now, zone, is24Hour)}"
        on == WatchTrigger.Screen -> "Watching $app"
        else -> "Watching $purpose"
    }
    val presence = when {
        status == WatchStatus.Failed -> Presence.Failed
        pending > 0 || renewable -> Presence.NeedsYou
        else -> Presence.Armed
    }
    val short = when {
        pending > 0 -> "Update ready"
        renewable -> "Watch · Renew"
        status == WatchStatus.Failed -> "Watch failed"
        else -> "Watch"
    }
    return ActivitySegment(ActivityKind.Watch, "Watch, ${mode.name}, $purpose, $label", label, presence,
        detail = purpose, wait = wait, compact = short)
}

private fun GroupSummary.boardSegment(selected: Boolean): ActivitySegment {
    val active = members.any { it.state.active }
    return ActivitySegment(
        ActivityKind.Board, "Subagent board, $agentCount, ${counts()}",
        when {
            active -> counts(activeOnly = true)
            hasSwarm -> "$agentCount · Board"
            else -> agentCount
        },
        if (active) Presence.Running else Presence.Idle, selected,
    )
}

/** What's going on in a chat, with what matters most to the owner first. */
internal fun activitySegments(
    watches: List<WatchView>, group: GroupSummary, now: Long = System.currentTimeMillis(),
    is24Hour: Boolean = false, zone: ZoneId = ZoneId.systemDefault(),
    boardSelected: Boolean = false, checklist: Checklist? = null, idle: Boolean = false,
    previewPorts: List<Int> = emptyList(), tasks: List<LinuxTask> = emptyList(),
    screenLive: Boolean = false, screenNeedsYou: Boolean = false, screenSelected: Boolean = false, tasksSelected: Boolean = false,
    browserTabs: List<BrowserTabSummary> = emptyList(), browserSelected: Boolean = false,
    call: ActivitySegment? = null, notice: WatchNotice? = null,
): List<ActivitySegment> = buildList {
    if (call != null) add(call)
    if (notice != null) add(notice.segment())
    if (browserTabs.isNotEmpty() || browserSelected) {
        val waiting = browserTabs.firstOrNull { it.handoffReason != null }
        val needsYou = browserTabs.any { it.handoffReason != null || it.ownerControl }
        val host = browserTabs.singleOrNull()?.hostOrTitle?.removePrefix("www.")?.ifBlank { "Browser" }
        val label = when {
            needsYou -> "Browser · Needs you"
            host != null -> "Browser · $host"
            browserTabs.isNotEmpty() -> "Browser · ${browserTabs.size} tabs"
            else -> "Browser ended"
        }
        val presence = when {
            needsYou -> Presence.NeedsYou
            // A page that's only open isn't work.
            browserTabs.any { it.loading } -> Presence.Running
            else -> Presence.Idle
        }
        val short = when {
            needsYou -> "Browser · Needs you"
            host != null -> host
            browserTabs.isNotEmpty() -> "${browserTabs.size} tabs"
            else -> "Browser ended"
        }
        add(ActivitySegment(ActivityKind.Browser, label, label, presence, browserSelected, waiting?.handoffReason, compact = short))
    }
    if (screenLive || screenSelected) {
        val label = if (!screenLive) "Screen ended" else if (screenNeedsYou) "Screen · Needs you" else "Screen live"
        add(ActivitySegment(ActivityKind.Screen, label, label,
            if (!screenLive) Presence.Idle else if (screenNeedsYou) Presence.NeedsYou else Presence.Running, screenSelected))
    }
    if (group.members.isNotEmpty()) add(group.boardSegment(boardSelected))
    else if (boardSelected) add(ActivitySegment(ActivityKind.Board, "Board", "Board", Presence.Idle, selected = true))
    if (previewPorts.isNotEmpty() || tasks.isNotEmpty() || tasksSelected) {
        val live = tasks.filter { it.active }
        val count = live.size + previewPorts.size
        val label = when {
            count > 1 -> "$count tasks"
            live.isNotEmpty() -> live.first().let { "${it.title} · ${compactElapsed(it.started, now) ?: "<1m"}" }
            count == 1 -> "Live :${previewPorts.single()}"
            tasks.isNotEmpty() -> tasks.first().let { "${it.title} · ${it.state}" }
            else -> "Preview ended"
        }
        add(ActivitySegment(ActivityKind.Tasks, "Open or stop tasks, $label", label,
            if (live.isNotEmpty()) Presence.Running else Presence.Idle, tasksSelected))
    }
    if (watches.size == 1) add(watches.single().watchSegment(now, is24Hour, zone))
    else if (watches.isNotEmpty()) {
        val each = watches.map { it.watchSegment(now, is24Hour, zone) }
        val label = "${watches.size} watches"
        add(ActivitySegment(ActivityKind.Watch, "$label, " + each.joinToString { it.description }, label,
            each.minOf { it.presence }, wait = watches.firstOrNull { it.mode == WatchMode.Live }?.wait))
    }
    checklist?.current?.let { step ->
        val label = "${checklist.progress} · ${step.text}"
        add(ActivitySegment(ActivityKind.Plan, "Plan, $label", label, if (idle) Presence.Idle else Presence.Armed,
            compact = "Plan · ${checklist.progress}"))
    }
}.sortedWith(compareBy({ it.rank }, { it.kind }))
