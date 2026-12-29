package dev.mandel.layer.helm

import dev.mandel.layer.helm.web.BrowserTabSummary
import java.time.ZoneId

internal sealed interface ActivityDetail {
    data object Plan : ActivityDetail
    data object Watches : ActivityDetail
}

internal enum class ActivityKind { Call, Plan, Watch, Board, Screen, Browser, Tasks }

internal data class ActivitySegment(
    val kind: ActivityKind,
    val description: String,
    val full: String,
    val compact: String,
    val minimal: String? = null,
    val ready: Boolean = false,
    val historical: Boolean = false,
    val selected: Boolean = false,
) {
    fun label(fits: (String) -> Boolean): String? =
        listOfNotNull(full, compact, minimal).distinct().firstOrNull(fits)
}

internal val WatchView.canPreview get() = on == WatchTrigger.Screen && display != null && !expired
internal val WatchView.canAccelerate get() = mode == WatchMode.Coasting && status == WatchStatus.Watching

internal fun WatchView.watchSegment(now: Long = System.currentTimeMillis(), is24Hour: Boolean = false,
    zone: ZoneId = ZoneId.systemDefault()): ActivitySegment {
    val label = when {
        pending > 0 -> "Update ready"
        renewable -> "Watch expired · Renew"
        status == WatchStatus.Installing -> "Starting…"
        checking -> "Checking…"
        mode == WatchMode.Live -> "● $purpose · every ${on.everySeconds}s"
        mode == WatchMode.Coasting -> "○ $purpose · ~15m"
        on is WatchTrigger.Timer -> "Check back at ${formatHumanTime(due ?: on.due, now, zone, is24Hour)}"
        on == WatchTrigger.Screen -> "Watching $app"
        else -> "Watching $purpose"
    }
    val compact = when {
        pending > 0 -> "Ready"
        renewable -> "Expired"
        mode == WatchMode.Live -> "● ${on.everySeconds}s"
        mode == WatchMode.Coasting -> "○ ~15m"
        else -> "Watching"
    }
    return ActivitySegment(ActivityKind.Watch, "Watch, ${mode.name}, $purpose, $label", label,
        compact, ready = pending > 0)
}

private fun GroupSummary.boardSegment(selected: Boolean): ActivitySegment {
    val active = members.count { it.state.active }
    val allWaiting = members.none { it.state == MemberState.Working }
    val total = agentCount
    val compact = when {
        active == 0 -> total
        allWaiting -> "$active waiting"
        else -> "$active active"
    }
    return ActivitySegment(
        ActivityKind.Board, "Subagent board, $total, ${counts()}",
        when {
            active > 0 -> counts(activeOnly = true)
            hasSwarm -> "$total · Board"
            else -> total
        },
        compact, (if (active == 0) members.size else active).toString(), historical = active == 0, selected = selected,
    )
}

internal fun activitySegments(
    watches: List<WatchView>, group: GroupSummary, now: Long = System.currentTimeMillis(),
    is24Hour: Boolean = false, zone: ZoneId = ZoneId.systemDefault(),
    boardSelected: Boolean = false, checklist: Checklist? = null, idle: Boolean = false,
    previewPorts: List<Int> = emptyList(), tasks: List<LinuxTask> = emptyList(),
    screenLive: Boolean = false, screenSelected: Boolean = false, tasksSelected: Boolean = false,
    browserTabs: List<BrowserTabSummary> = emptyList(), browserSelected: Boolean = false,
): List<ActivitySegment> = buildList {
    checklist?.current?.let { step ->
        val label = "${checklist.progress} · ${step.text}"
        add(ActivitySegment(ActivityKind.Plan, "Plan, $label", label, checklist.progress, historical = idle))
    }
    if (watches.size == 1) add(watches.single().watchSegment(now, is24Hour, zone))
    else if (watches.isNotEmpty()) {
        val label = "${watches.size} watches"
        add(ActivitySegment(ActivityKind.Watch, "$label, " + watches.joinToString { it.watchSegment(now, is24Hour, zone).description },
            label, watches.size.toString(), ready = watches.any { it.pending > 0 }))
    }
    if (group.members.isNotEmpty()) add(group.boardSegment(boardSelected))
    else if (boardSelected) add(ActivitySegment(ActivityKind.Board, "Board", "Board", "Board", selected = true))
    if (screenLive || screenSelected) {
        val label = if (screenLive) "Screen live" else "Screen ended"
        add(ActivitySegment(ActivityKind.Screen, label, label, "Screen", selected = screenSelected))
    }
    if (browserTabs.isNotEmpty() || browserSelected) {
        val ready = browserTabs.any { it.handoffReason != null || it.ownerControl }
        val count = browserTabs.size
        val label = when {
            ready -> "Browser · Needs you"
            count == 1 -> "Browser · ${browserTabs.single().hostOrTitle}"
            count > 1 -> "$count tabs · Browser"
            else -> "Browser ended"
        }
        val compact = if (!ready && count > 1) "$count tabs" else "Browser"
        add(ActivitySegment(ActivityKind.Browser, label, label, compact, ready = ready, selected = browserSelected))
    }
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
        add(ActivitySegment(ActivityKind.Tasks, "Open or stop tasks, $label", label, "Tasks", selected = tasksSelected))
    }
}
