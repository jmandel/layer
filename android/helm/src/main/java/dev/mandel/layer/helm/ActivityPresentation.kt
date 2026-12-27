package dev.mandel.layer.helm

import java.time.ZoneId

internal sealed interface ActivityDetail {
    data class Watch(val token: String) : ActivityDetail
    data object Waits : ActivityDetail
}

internal enum class ActivityKind { Watch, Board, Waits }

internal data class ActivitySegment(
    val kind: ActivityKind,
    val description: String,
    val full: String,
    val compact: String,
    val minimal: String? = null,
    val deadline: Long? = null,
    val ready: Boolean = false,
    val historical: Boolean = false,
) {
    // An empty label with a deadline means countdown only. Null means icon only.
    fun label(count: Int, fits: (String) -> Boolean): String? =
        listOfNotNull(full.takeIf { count < 3 }, compact, minimal).distinct().firstOrNull(fits)
}

internal fun remainingSeconds(deadline: Long, elapsed: Long) =
    ((deadline - elapsed).coerceAtLeast(0) + 999) / 1000

internal fun countdownText(seconds: Long) = "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"

internal val LiveWatchView.canCheck get() = state == WatchState.Armed && !checking && !expired
internal val LiveWatchView.canPreview get() = on.screen && display != null && !expired

internal fun LiveWatchView.watchSegment(): ActivitySegment {
    val status = when {
        state == WatchState.Ready -> "Update ready"
        state == WatchState.Installing -> "Starting…"
        checking -> "Checking…"
        else -> null
    }
    val label = status ?: when {
        on.screen -> "Watching $app"
        on.notification != null -> "Watching notifications"
        on.everySeconds != null -> "Watching every ${on.everySeconds}s"
        else -> "Watching"
    }
    val ready = state == WatchState.Ready
    return ActivitySegment(
        ActivityKind.Watch, "Live watch, ${status ?: "Watching $summary"}, $purpose",
        label, if (ready) "Ready" else status.orEmpty(), "…".takeIf { status != null && !ready },
        deadline = deadline.takeIf { status == null }, ready = ready,
    )
}

private fun GroupSummary.boardSegment(): ActivitySegment {
    val active = members.count { it.state.active }
    val allWaiting = members.none { it.state == MemberState.Working }
    val total = "${members.size} ${if (members.size == 1) "agent" else "agents"}"
    val compact = when {
        active == 0 -> "Board"
        allWaiting -> "$active waiting"
        else -> "$active active"
    }
    return ActivitySegment(
        ActivityKind.Board, "Subagent board, $total, ${counts()}",
        if (active == 0) "Board · $total" else counts(activeOnly = true),
        compact, (if (active == 0) members.size else active).toString(), historical = active == 0,
    )
}

internal fun Plan.visibleWait(chatId: String, now: Long) =
    source == chatId && spec.waitHop > 0 && deadline > now &&
        (active || state == JobState.Ready || state == JobState.Admitting)

internal fun waitLabel(
    p: Plan,
    now: Long = System.currentTimeMillis(),
    is24Hour: Boolean = false,
    zone: ZoneId = ZoneId.systemDefault(),
): String = when {
    !p.active -> "Waiting for chat"
    p.spec.kind == JobKind.NOTIFICATION_WAIT -> "Waiting for notification"
    p.spec.kind == JobKind.WATCH -> formatCadence(p.spec, is24Hour = is24Hour)
    p.next > 0 -> "Waiting until ${formatHumanTime(p.next, now, zone, is24Hour)}"
    else -> p.spec.name
}

internal fun activitySegments(
    watch: LiveWatchView?,
    group: GroupSummary,
    waits: List<Plan>,
    now: Long,
    is24Hour: Boolean,
    zone: ZoneId = ZoneId.systemDefault(),
): List<ActivitySegment> = buildList {
    watch?.let { add(it.watchSegment()) }
    if (group.members.isNotEmpty()) add(group.boardSegment())
    if (waits.isNotEmpty()) {
        val count = waits.size
        val compact = if (count == 1) "1 wait" else "$count waits"
        val next = waits.filter { it.active && it.next > now }.minOfOrNull { it.next }
        val full = when {
            count == 1 -> waitLabel(waits.single(), now, is24Hour, zone)
            next != null -> "$compact · Next ${formatHumanTime(next, now, zone, is24Hour)}"
            else -> compact
        }
        add(ActivitySegment(ActivityKind.Waits, "Scheduled waits, $full", full, compact, count.toString()))
    }
}
