package dev.mandel.layer.helm

import dev.mandel.layer.helm.call.CallState
import dev.mandel.layer.helm.call.CallSummary
import dev.mandel.layer.helm.call.ongoing
import dev.mandel.layer.helm.web.BrowserTabSummary
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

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
    val spoken: String = presence.spoken,
) {
    /** Something the owner has to know of, even while it's out of sight. */
    val urgent get() = presence == Presence.NeedsYou || presence == Presence.Failed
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

/** It still watches. One that's failed or over is only there for what the owner can do about it. */
internal val WatchView.healthy get() = !expired && (status == WatchStatus.Watching || status == WatchStatus.Installing)
internal val WatchView.canPreview get() = on is WatchTrigger.Screen && display != null && !expired
internal fun WatchView.canAccelerateAt(now: Long = System.currentTimeMillis()) =
    mode == WatchMode.Coasting && status == WatchStatus.Watching && !waiting(now)

/** What stopping it does. One that's over has only its update left to drop. */
internal val WatchView.stopLabel get() =
    if (pending > 0 && (!repeat || status != WatchStatus.Watching)) "Cancel pending update" else "Stop watching"

/** A time within a line, like "tomorrow 8:00 AM". The day is left out when it's that of [beside]. */
internal fun windowTime(at: Long, now: Long, is24Hour: Boolean = false, zone: ZoneId = ZoneId.systemDefault(),
    beside: Long = now): String {
    val moment = Instant.ofEpochMilli(at).atZone(zone)
    fun day(time: Long) = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
    fun format(pattern: String) = DateTimeFormatter.ofPattern(pattern, Locale.getDefault()).format(moment)
    val time = format(if (is24Hour) "HH:mm" else "h:mm a")
    val date = moment.toLocalDate()
    if (date == day(beside)) return time
    val today = day(now)
    val name = when (ChronoUnit.DAYS.between(today, date)) {
        0L -> "today"
        1L -> "tomorrow"
        -1L -> "yesterday"
        in -6L..6L -> format("EEE")
        else -> format(if (date.year == today.year) "MMM d" else "MMM d, yyyy")
    }
    return "$name $time"
}

/** When its window closes, or null if nothing closes it or it's over already. */
private fun WatchView.windowEnd(now: Long, is24Hour: Boolean, zone: ZoneId): String? =
    until?.takeIf { status == WatchStatus.Watching }
        ?.let { windowTime(it, now, is24Hour, zone, beside = from?.takeIf { waiting(now) } ?: now) }

/** "Starts …" before its window opens, "Until …" within one that closes, and otherwise null. */
internal fun WatchView.watchWindow(now: Long = System.currentTimeMillis(), is24Hour: Boolean = false,
    zone: ZoneId = ZoneId.systemDefault()): String? {
    val end = windowEnd(now, is24Hour, zone)
    val start = from?.takeIf { waiting(now) } ?: return end?.let { "Until $it" }
    return listOfNotNull("Starts ${windowTime(start, now, is24Hour, zone)}", end?.let { "until $it" }).joinToString(" · ")
}

/** How it stands, for a row that already has its purpose as the title. */
internal fun WatchView.watchStatusLine(now: Long = System.currentTimeMillis(), is24Hour: Boolean = false,
    zone: ZoneId = ZoneId.systemDefault()): String {
    val trigger = when (on) {
        is WatchTrigger.Poll -> if (mode == WatchMode.Live) "Every ${on.seconds}s" else "About every 15 min"
        is WatchTrigger.Notification -> "Notifications"
        is WatchTrigger.Timer -> windowTime(due ?: on.due, now, is24Hour, zone).let {
            if (it.first().isDigit()) "Check back at $it" else "Check back $it"
        }
        is WatchTrigger.Cdp -> "Browser events · ${timeLeft(now)}"
        is WatchTrigger.Screen -> "Screen changes"
        WatchTrigger.TaskExit -> "Task exit"
    }
    val end = windowEnd(now, is24Hour, zone)?.let { "until $it" }
    return when {
        pending > 0 -> listOfNotNull("Update ready", end).joinToString(" · ")
        status == WatchStatus.Failed -> "Failed"
        renewable -> "Expired · Renew"
        status == WatchStatus.Expired -> "Expired"
        // With both ends there's no room left for the trigger.
        waiting(now) -> listOfNotNull(watchWindow(now, is24Hour, zone), trigger.takeIf { end == null }).joinToString(" · ")
        else -> listOfNotNull(trigger, end).joinToString(" · ")
    }
}

/** How long it goes on waiting, in words. */
internal fun WatchView.timeLeft(now: Long): String {
    val left = expiresAt - now
    return if (left < 60_000) "<1 min left" else "${(left + 59_999) / 60_000} min left"
}

/** Null unless it checks at intervals, and has begun to. */
internal fun WatchView.waitAt(now: Long = System.currentTimeMillis()): Wait? {
    if (on !is WatchTrigger.Poll || status != WatchStatus.Watching || waiting(now)) return null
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
        waiting(now) -> watchWindow(now, is24Hour, zone).orEmpty()
        checking -> "Checking…"
        mode == WatchMode.Live -> "$purpose · every ${on.everySeconds}s"
        mode == WatchMode.Coasting -> "$purpose · ~15m"
        on is WatchTrigger.Timer -> "Check back at ${formatHumanTime(due ?: on.due, now, zone, is24Hour)}"
        on is WatchTrigger.Screen -> "Watching $app"
        on is WatchTrigger.Cdp -> "Watching ${on.tabName} · ${timeLeft(now)}"
        else -> "Watching $purpose"
    }
    val presence = when {
        status == WatchStatus.Failed -> Presence.Failed
        pending > 0 || renewable -> Presence.NeedsYou
        else -> Presence.Armed
    }
    val how = if (waiting(now)) "Scheduled" else mode.name
    return ActivitySegment(ActivityKind.Watch, "Watch, $how, $purpose, $label", label, presence,
        detail = purpose, wait = waitAt(now))
}

/** Pending requests have their own consent cards above the dock. */
internal fun List<CallSummary>.dockCall(selectedId: String?): CallSummary? =
    firstOrNull { it.ongoing } ?: firstOrNull {
        it.id == selectedId && it.state == CallState.ENDED && it.connectedAt != null
    }

internal fun BrowserTabSummary.usedIn(run: Run?) = run != null && usedAt >= run.startedAt

private fun GroupSummary.boardSegment(selected: Boolean, pending: Set<String>): ActivitySegment {
    val (running, queued, waiting) = capacity(pending)
    val active = running > 0 || queued > 0
    val progress = buildList {
        if (running > 0) add("$running working")
        if (queued > 0) add("$queued queued")
        if (waiting > 0) add("$waiting waiting")
    }.joinToString(" · ")
    return ActivitySegment(
        ActivityKind.Board, "Subagent board, $agentCount, ${if (active) progress else counts()}",
        when {
            active -> progress
            hasSwarm -> "$agentCount · Board"
            else -> agentCount
        },
        if (active) Presence.Running else Presence.Idle, selected,
    )
}

/** What the dock's toggle says of the [hidden] items, the most urgent by name. */
internal fun trayDescription(hidden: List<ActivitySegment>): String {
    val urgent = hidden.firstOrNull { it.urgent } ?: return "${hidden.size} more"
    val what = if (urgent.kind == ActivityKind.Alert) urgent.full else "${urgent.kind.name} ${urgent.presence.spoken.lowercase()}"
    return "${hidden.size} more, $what"
}

/** A line under the step that started something, for as long as the step is there. [callId] is null for agents. */
internal data class ThreadReceipt(val text: String, val callId: String? = null)

/** How many agents, and how many of them wait when nothing else is moving. */
internal fun GroupSummary.receipt(queued: Set<String>): String {
    val now = capacity(queued)
    return if (now.running + now.queued > 0 || now.waiting == 0) agentCount else "$agentCount · ${now.waiting} waiting"
}

internal val CallSummary.duration get() = connectedAt?.let { start -> endedAt?.let { workDuration(it - start) } }

/** Receipts by the entry they belong under: agents from when they're spawned, a call once it was answered and is over. */
internal fun threadReceipts(calls: List<CallSummary>, group: GroupSummary, queued: Set<String>): Map<String, List<ThreadReceipt>> {
    val spawned = group.members.groupBy { it.originEntryId }.map { (origin, members) ->
        origin to ThreadReceipt(group.copy(members = members).receipt(queued))
    }
    val called = calls.filter { it.state == CallState.ENDED && it.connectedAt != null }.sortedBy { it.startedAt }.map {
        it.originEntryId to ThreadReceipt(listOfNotNull("Call", it.displayLabel, it.duration).joinToString(" · "), it.id)
    }
    return buildMap<String, List<ThreadReceipt>> {
        for ((origin, receipt) in spawned + called) if (origin != null) put(origin, get(origin).orEmpty() + receipt)
    }
}

/** What there is to look back at: calls under way and those that were answered, newest first. */
internal fun List<CallSummary>.kept() = filter { it.ongoing || it.state == CallState.ENDED && it.connectedAt != null }
    .sortedByDescending { it.startedAt }

/** Whether the owner can close them all without taking a page from anyone. */
internal fun List<BrowserTabSummary>.closable(runs: Map<String, Run>) = isNotEmpty() &&
    none { it.usedIn(runs[it.chatId]) || it.handoffReason != null || it.taken }

/** What's going on in a chat, with what matters most to the owner first. */
internal fun activitySegments(
    watches: List<WatchView>, group: GroupSummary, now: Long = System.currentTimeMillis(),
    is24Hour: Boolean = false, zone: ZoneId = ZoneId.systemDefault(),
    boardSelected: Boolean = false, checklist: Checklist? = null, idle: Boolean = false,
    previewPorts: List<Int> = emptyList(), tasks: List<LinuxTask> = emptyList(),
    screenLive: Boolean = false, screenNeedsYou: Boolean = false, screenSelected: Boolean = false, tasksSelected: Boolean = false,
    browserTabs: List<BrowserTabSummary> = emptyList(), browserSelected: Boolean = false,
    call: ActivitySegment? = null, notice: WatchNotice? = null,
    queued: Set<String> = emptySet(), runs: Map<String, Run> = emptyMap(), held: ActivityKind? = null,
    watchesSelected: Boolean = false, planSelected: Boolean = false,
): List<ActivitySegment> = buildList {
    if (call != null) add(call)
    if (notice != null) add(notice.segment())
    if (browserTabs.isNotEmpty() || browserSelected) {
        val waiting = browserTabs.firstOrNull { it.handoffReason != null }
        val needsYou = browserTabs.any { it.handoffReason != null || it.taken }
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
            browserTabs.any { it.loading || it.usedIn(runs[it.chatId]) } -> Presence.Running
            else -> Presence.Idle
        }
        add(ActivitySegment(ActivityKind.Browser, label, label, presence, browserSelected, waiting?.handoffReason))
    }
    if (screenLive || screenSelected) {
        val label = if (!screenLive) "Last screen" else if (screenNeedsYou) "Screen · Needs you" else "Screen live"
        add(ActivitySegment(ActivityKind.Screen, label, label,
            if (!screenLive) Presence.Idle else if (screenNeedsYou) Presence.NeedsYou else Presence.Running, screenSelected))
    }
    if (group.members.isNotEmpty()) add(group.boardSegment(boardSelected, queued))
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
        val presence = when {
            live.isNotEmpty() -> Presence.Running
            previewPorts.isNotEmpty() -> Presence.Armed
            else -> Presence.Idle
        }
        add(ActivitySegment(ActivityKind.Tasks, "Open or stop tasks, $label", label, presence, tasksSelected,
            spoken = if (presence == Presence.Armed) "Live" else presence.spoken))
    }
    if (watches.size == 1) add(watches.single().watchSegment(now, is24Hour, zone).copy(selected = watchesSelected))
    else if (watches.isNotEmpty()) {
        val each = watches.map { it.watchSegment(now, is24Hour, zone) }
        val label = "${watches.size} watches"
        add(ActivitySegment(ActivityKind.Watch, "$label, " + each.joinToString { it.description }, label,
            each.minOf { it.presence }, watchesSelected, wait = watches.firstOrNull { it.mode == WatchMode.Live }?.waitAt(now)))
    } else if (watchesSelected) add(ActivitySegment(ActivityKind.Watch, "Watch ended", "Watch ended", Presence.Idle, selected = true))
    val step = checklist?.current
    if (checklist != null && step != null) {
        val label = "${checklist.progress} · ${step.text}"
        add(ActivitySegment(ActivityKind.Plan, "Plan, $label", label, if (idle) Presence.Idle else Presence.Armed, planSelected))
    } else if (planSelected) {
        val label = if (checklist == null) "Plan cleared" else "Plan · Done"
        add(ActivitySegment(ActivityKind.Plan, label, label, Presence.Idle, selected = true))
    }
}.filter {
    // Pages stay within reach for as long as the chat has any. Whatever else is over makes room.
    it.presence != Presence.Idle || (it.selected && it.kind == held) || (it.kind == ActivityKind.Browser && browserTabs.isNotEmpty())
}
    .sortedWith(compareBy({ it.rank }, { it.kind }))
