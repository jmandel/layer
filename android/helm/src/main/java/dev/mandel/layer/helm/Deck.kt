package dev.mandel.layer.helm

import dev.mandel.layer.helm.call.CallState
import dev.mandel.layer.helm.call.CallSummary

import java.time.Instant
import java.time.ZoneId

internal enum class DeckWidthTier {
    Narrow, Medium, Wide;

    companion object {
        fun at(width: Float) = when {
            width < 240 -> Narrow
            width < 400 -> Medium
            else -> Wide
        }
    }
}

internal data class ScreenFact(
    val chatId: String, val display: Int, val shape: Shape, val preview: PreviewAvailability,
    val app: String, val suggestHandoff: Boolean,
)

internal data class RunFact(
    val chatId: String, val startedAt: Long, val status: String, val rootId: String = chatId,
    val screen: ScreenFact? = null, val ownership: ScreenOwnership = ScreenOwnership.Helm,
    val model: String? = null, val routineId: String? = null, val claimId: String? = null,
)

internal fun Run.runFact() = RunFact(chatId, startedAt, ownerStatus, rootId,
    screen?.let { ScreenFact(chatId, it, shape, preview, appLabel, HandoffHint.shouldSuggest(preview, screenErrors)) },
    ownership, routineModel?.label ?: chatModel, routineId, claimId)

internal data class PreviewFact(val id: String, val chatId: String, val port: Int, val title: String, val expiresAt: Long)
internal fun ExposedPort.previewFact() = PreviewFact(id, chatId, guestPort, title, expiresAt)

// Retain the inputs to watchSegment, including the mode but not its constantly extended lease.
internal data class WatchFact(val view: WatchView)
internal fun WatchView.watchFact() = WatchFact(WatchView(chatId, id, purpose, on, "", expiresAt, status,
    expired = expired, app = app, repeat = repeat, liveUntil = liveUntil?.let { 1L }, pending = pending,
    due = due.takeIf { on is WatchTrigger.Timer }, from = from, until = until))

internal data class WorkerFact(
    val rootId: String, val chatId: String, val name: String, val state: MemberState, val queued: Boolean = false,
)

internal data class Health(
    val connected: Boolean = false, val vm: Linux.VmState = Linux.VmState.Unknown,
    val model: String = "Auto", val phoneIssue: String? = null,
    val needsModel: Boolean = false, val needsUpdate: Boolean = false,
)

internal data class DeckInput(
    val inventory: List<Head>? = null, val jobs: JobList = JobList(), val alarmAccess: Boolean = true,
    val runs: List<RunFact> = emptyList(), val workers: List<WorkerFact> = emptyList(),
    val previews: List<PreviewFact> = emptyList(), val watches: List<WatchFact> = emptyList(),
    val health: Health = Health(), val now: Long = 0,
    val activity: ActivitySnapshot = ActivitySnapshot(),
    val routines: RoutineActivitySnapshot = RoutineActivitySnapshot(),
    val tasks: List<LinuxTask> = emptyList(),
    val calls: List<CallSummary> = emptyList(),
)

internal data class WorkUnit(
    val id: String, val title: String, val runs: List<RunFact>, val workers: List<WorkerFact>,
    val previews: List<PreviewFact>, val watches: List<WatchFact>,
    val routine: Plan? = null, val claimId: String? = null, val claimedAt: Long? = null,
    val tasks: List<LinuxTask> = emptyList(),
    val calls: List<CallSummary> = emptyList(),
) {
    val coordinator = runs.find { it.chatId == id }
    val startedAt = claimedAt ?: runs.minOfOrNull { it.startedAt }
    val queued = workers.count { it.queued }
    val slots = workers.count { it.state == MemberState.Working && !it.queued }
    val running = claimId != null || runs.isNotEmpty() || slots + queued > 0
    val routineId = routine?.id ?: coordinator?.routineId
}

internal enum class NeedTarget { Chat, Job, Routines, Phone, Model, Settings }
internal data class Need(val key: String, val title: String, val detail: String, val target: NeedTarget, val id: String = "",
    val trigger: RoutineDetail.Trigger? = null, val presence: Presence = Presence.NeedsYou,
    /** What its button says. */
    val action: String = when (target) {
        NeedTarget.Chat -> "Open chat"
        NeedTarget.Job, NeedTarget.Routines -> "Review"
        NeedTarget.Phone, NeedTarget.Model, NeedTarget.Settings -> "Fix this"
    })

/** How a routine's trigger stands with the owner, for the Deck and Home alike. Null when it asks nothing of them. */
internal val Occurrence.need: Presence? get() = when (state) {
    TriggerState.NeedsOwner, TriggerState.Unresolved -> Presence.NeedsYou
    TriggerState.Failed -> Presence.Failed
    else -> null
}
internal val Occurrence.needDetail get() = summary.ifBlank {
    when (state) {
        TriggerState.NeedsOwner -> "Needs your decision"
        TriggerState.Failed -> "Routine failed"
        else -> "Routine needs review"
    }
}
internal fun WatchFact.renewDetail() = "${view.purpose} · Watch expired"
internal const val HANDOFF_DETAIL = "Return control or retry"
internal data class PastRun(val at: Long, val failed: Boolean)
internal data class HorizonTick(val fraction: Float, val failed: Boolean)

internal data class Deck(
    val ready: Boolean = false, val firstRun: Boolean = false, val units: List<WorkUnit> = emptyList(),
    val needs: List<Need> = emptyList(), val wakes: List<Wake> = emptyList(),
    /** [wakes] and the runs that needn't be on time. */
    val upcoming: List<Wake> = emptyList(), val listening: Int = 0,
    val health: Health = Health(), val activity: ActivitySnapshot = ActivitySnapshot(),
    val routines: RoutineActivitySnapshot = RoutineActivitySnapshot(),
    val tasks: List<LinuxTask> = emptyList(),
    val lanes: List<Plan> = emptyList(), val active: Int = 0, val paused: Int = 0,
) {
    data class Wake(val job: String, val title: String, val at: Long)

    val running = units.filter { it.running }
    val busy = running.isNotEmpty() || needs.isNotEmpty() || units.any { it.tasks.isNotEmpty() || it.calls.isNotEmpty() }
    val quiet = ready && !firstRun && !busy
    val title = when {
        !ready -> ""
        running.isNotEmpty() -> "${running.size} running"
        !busy -> "Overview"
        else -> "Now"
    }
}

private fun DeckInput.attention(data: Dashboard): List<Need> {
    val needs = linkedMapOf<String, Need>()
    fun add(key: String, title: String, detail: String, target: NeedTarget, id: String = "",
        trigger: RoutineDetail.Trigger? = null, presence: Presence = Presence.NeedsYou, action: String? = null) {
        needs.putIfAbsent(key, Need(key, title, detail, target, id, trigger, presence).let { if (action == null) it else it.copy(action = action) })
    }
    fun chat(id: String, detail: String, presence: Presence = Presence.NeedsYou, action: String? = null) =
        add("chat/$id", data.titles[id] ?: "Chat", detail, NeedTarget.Chat, id, presence = presence, action = action)
    fun trigger(t: Occurrence) = add(t.chat?.let { "chat/$it" } ?: "trigger/${t.id}", t.name, t.needDetail,
        NeedTarget.Job, t.job, RoutineDetail.Trigger(t.id), t.need ?: Presence.NeedsYou)

    // All that waits for the owner goes before all that failed, so a chat with both is under the first, as in Home.

    for (call in calls) if (call.state == CallState.AWAITING_OWNER)
        chat(call.chatId, "Approve call · ${call.displayLabel}", action = "Review call")
    data.handoffs.forEach { chat(it, HANDOFF_DETAIL) }
    for (head in inventory.orEmpty()) if (head.asks) {
        val question = head.summary.removePrefix("Question · ").ifBlank { "Question for you" }
        add("chat/${head.id}", question, "${head.title} · Question", NeedTarget.Chat, head.id, action = "Answer")
    }
    data.needsOwner.filter { it.state == TriggerState.NeedsOwner }.forEach(::trigger)
    for (proposal in data.proposals) {
        val plan = proposal.plan
        val key = if (plan.source.isEmpty()) "job/${plan.id}" else "chat/${plan.source}"
        add(key, plan.spec.name, "Review routine proposal", NeedTarget.Routines)
    }
    with(health) {
        if (needsUpdate) add("update", "Update Layer", "Helm needs a newer version", NeedTarget.Settings)
        if (needsModel) add("model", "Allow model access", "Open Layer", NeedTarget.Model)
        phoneIssue?.let { add("phone", it, "Phone control", NeedTarget.Phone) }
    }
    for (p in data.attention) if (p.active && p.requiresExactAlarm && !alarmAccess)
        add("job/${p.id}", p.spec.name, "Grant alarm access", NeedTarget.Job, p.id)
    for ((w) in watches) if (w.pending > 0) chat(w.chatId, "${w.purpose} · Update ready")
    data.needsOwner.filter { it.state == TriggerState.Unresolved }.forEach(::trigger)
    for (w in watches) if (w.view.renewable) chat(w.view.chatId, w.renewDetail())
    data.needsOwner.filter { it.need == Presence.Failed }.forEach(::trigger)
    for (issue in data.issues) {
        if (issue.source.isNotEmpty()) chat(issue.source, friendlyRoutineReason(issue.reason), Presence.Failed)
        else add("issue/${issue.id}", "Delivery", friendlyRoutineReason(issue.reason), NeedTarget.Routines, presence = Presence.Failed)
    }
    for (p in data.attention) {
        val reason = p.reason ?: jobs.issues.find { it.id == p.id }?.reason
        add("job/${p.id}", p.spec.name, reason?.let(::friendlyRoutineReason) ?: "Paused after repeated failures",
            NeedTarget.Job, p.id, presence = Presence.Failed)
    }
    return needs.values.toList()
}

internal fun deck(input: DeckInput): Deck = with(input) {
    val heads = inventory ?: return Deck()
    if (!jobs.loaded) return Deck()
    val data = dashboard(jobs, heads, runs.associate { it.chatId to it.ownership }, alarmAccess, "", now)
    val byRoot = runs.groupBy { it.rootId }
    val groups = workers.filter { it.state.active || it.queued }.groupBy { it.rootId }
    val activeCalls = calls.filter { it.state != CallState.ENDED }.groupBy { it.chatId }
    val activeTasks = tasks.filter { it.active }.groupBy { it.chatId }
    val ports = previews.groupBy { it.chatId }
    val watching = watches.filter {
        !it.view.expired && (it.view.status == WatchStatus.Watching || it.view.status == WatchStatus.Installing)
    }.groupBy { it.view.chatId }
    val plans = jobs.plans.associateBy { it.id }
    // The claim exists before admission and between script and chat execution.
    val attached = runs.mapNotNullTo(mutableSetOf()) { it.routineId }
    val pending = data.running.filter { it.id !in attached }.associateBy { "routine/${it.id}" }
    val units = (pending.keys + byRoot.keys + groups.keys + ports.keys + watching.keys + activeTasks.keys + activeCalls.keys).map { id ->
        val live = byRoot[id].orEmpty()
        val root = live.find { it.chatId == id }
        val plan = pending[id] ?: plans[root?.routineId]
        val title = plan?.spec?.name ?: data.titles[id] ?: root?.status ?: "Chat"
        val claim = root?.claimId ?: plan?.let { jobs.running[it.id] }
        WorkUnit(id, title, live, groups[id].orEmpty(), ports[id].orEmpty(), watching[id].orEmpty(),
            plan, claim, claim?.let { key -> jobs.history.find { it.id == key }?.at }, activeTasks[id].orEmpty(), activeCalls[id].orEmpty())
    }.sortedWith(compareBy<WorkUnit> { it.startedAt ?: Long.MAX_VALUE }.thenBy { it.id })

    val armed = (data.active + data.running).filter { it.wakeable }
    val wakes = armed.mapNotNull { p ->
        p.alarmDue?.takeIf { it > 0 }?.let { Deck.Wake(p.id, p.spec.name, it) }
    }.sortedBy { it.at }
    val upcoming = armed.filter { it.spec.phased || it.notification == null }.mapNotNull { p ->
        (if (p.spec.phased) p.timeoutAt else p.next)?.takeIf { it > 0 }?.let { Deck.Wake(p.id, p.spec.name, it) }
    }.sortedBy { it.at }
    val needs = attention(data)
    val recent = routines.runs24h
    val lanes = (recent.keys.mapNotNull(plans::get) + wakes.mapNotNull { plans[it.job] } + armed)
        .distinctBy { it.id }.take(4)
    Deck(ready = true, firstRun = heads.isEmpty() && jobs.plans.isEmpty() && jobs.pending.isEmpty() &&
        jobs.history.isEmpty() && jobs.triggers.isEmpty() && units.isEmpty() && needs.isEmpty() &&
        !activity.hasHistory && routines.counts7d.total == 0,
        units = units, needs = needs, wakes = wakes, upcoming = upcoming, listening = armed.count { it.notification != null },
        health = health, activity = activity, routines = routines, lanes = lanes,
        active = jobs.plans.count { it.active }, paused = jobs.plans.count { it.state == JobState.Paused })
}

/** Nothing is asked of the owner and nothing runs. What comes next, if anything does. */
internal fun quietLine(deck: Deck, now: Long, zone: ZoneId = ZoneId.systemDefault(), is24Hour: Boolean = false): String {
    val next = deck.upcoming.firstOrNull { it.at > now } ?: return "All clear · Nothing scheduled"
    return "All clear · Next: ${next.title}, ${formatHumanTime(next.at, now, zone, is24Hour)}"
}

/** Something Helm depends on isn't there. Linux being off is not that: it starts when it's needed. */
internal val Health.degraded get() = !connected || phoneIssue != null || needsModel || needsUpdate

private const val HALF_WINDOW = 12 * HOUR

internal fun horizon(deck: Deck, now: Long, job: String? = null): List<HorizonTick> = buildList {
    fun position(at: Long) = (at - now + HALF_WINDOW).toFloat() / (2 * HALF_WINDOW)
    for ((id, runs) in deck.routines.runs24h) {
        if (job != null && id != job) continue
        for (run in runs) if (run.at in now - HALF_WINDOW..now) add(HorizonTick(position(run.at), run.failed))
    }
    for (wake in deck.wakes) {
        if (job != null && wake.job != job) continue
        if (wake.at > now && wake.at <= now + HALF_WINDOW) add(HorizonTick(position(wake.at), false))
    }
}.sortedBy { it.fraction }

internal fun currentHour(now: Long) = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault())
    .truncatedTo(java.time.temporal.ChronoUnit.HOURS).toInstant().toEpochMilli()

internal fun nextBoundaryMs(deck: Deck, now: Long): Long? {
    if (!deck.ready) return null
    var next: Long? = null
    fun consider(at: Long) {
        if (at > now && at < (next ?: Long.MAX_VALUE)) next = at
    }
    for (unit in deck.units) {
        fun elapsed(start: Long) = consider(start + ((now - start).coerceAtLeast(0) / 60_000 + 1) * 60_000)
        unit.startedAt?.let(::elapsed)
        unit.calls.forEach { it.connectedAt?.let(::elapsed) }
        unit.tasks.forEach { elapsed(it.started) }
        unit.previews.forEach { consider(it.expiresAt) }
        unit.watches.forEach { it.view.due?.let(::consider) }
    }
    deck.upcoming.forEach { consider(it.at) }
    for (wake in deck.wakes) {
        consider(wake.at)
        consider(wake.at - HALF_WINDOW)
    }
    deck.routines.runs24h.values.forEach { runs -> runs.forEach { consider(it.at + HALF_WINDOW + 1) } }
    if (!deck.firstRun) consider(currentHour(now) + HOUR)
    return next
}

/** What search can be narrowed to. Home's groups tell the rest apart. */
internal enum class ChatFilter(val label: String, val emptyLabel: String) {
    Resources("Resources", "No chats with live resources"),
    Archived("Archived", "No archived chats"),
}

/** Its question still waits. Archiving the chat was an answer of sorts. */
internal val Head.asks get() = hasPendingQuestion && archivedAt == null

internal data class ChatLiveState(
    val running: Boolean = false,
    val workingAgents: Int = 0,
    val queuedAgents: Int = 0,
    val allocatedAgents: Int = 0,
    val previewPorts: List<Int> = emptyList(),
    val watches: Int = 0,
    val hasScreen: Boolean = false,
    val hasQuestion: Boolean = false,
    val needsAttention: Boolean = false,
    val failed: Boolean = false,
    val tasks: Int = 0,
    val calls: Int = 0,
) {
    val hasResources: Boolean
        get() = calls > 0 || tasks > 0 || previewPorts.isNotEmpty() || watches > 0 || hasScreen || allocatedAgents > 0
    val needsYou: Boolean
        get() = hasQuestion || needsAttention
}

internal fun ChatFilter.matches(head: Head, state: ChatLiveState?): Boolean = when (this) {
    ChatFilter.Resources -> state?.hasResources == true
    ChatFilter.Archived -> head.archivedAt != null
}

internal fun chatLiveStates(
    heads: List<Head>,
    runs: Collection<RunFact>,
    workers: Collection<WorkerFact>,
    previews: Collection<PreviewFact>,
    watches: Collection<WatchFact>,
    jobs: JobList = JobList(),
    tasks: Collection<LinuxTask> = emptyList(),
    calls: Collection<CallSummary> = emptyList(),
): Map<String, ChatLiveState> {
    val runsByRoot = runs.groupBy { it.rootId }
    val workersByRoot = workers.filter { it.state.active || it.queued }.groupBy { it.rootId }
    val callsByChat = calls.filter { it.state != CallState.ENDED }.groupBy { it.chatId }
    val tasksByChat = tasks.filter { it.active }.groupingBy { it.chatId }.eachCount()
    val previewsByChat = previews.groupBy { it.chatId }
    val watchesByChat = watches.groupBy { it.view.chatId }
    fun triggered(presence: Presence) = jobs.triggers.filter { it.need == presence }.mapNotNull { it.chat }.toSet()
    val triggerNeeds = triggered(Presence.NeedsYou)
    val failedChats = triggered(Presence.Failed) + jobs.issues.map { it.source }.filter(String::isNotEmpty)
    val proposalChats = jobs.pending.mapNotNull { it.plan.source.takeIf(String::isNotEmpty) }.toSet()
    val headById = heads.associateBy { it.id }
    val ids = linkedSetOf<String>().apply {
        heads.forEach { add(it.id) }
        addAll(runsByRoot.keys)
        addAll(workersByRoot.keys)
        addAll(callsByChat.keys)
        addAll(tasksByChat.keys)
        addAll(previewsByChat.keys)
        addAll(watchesByChat.keys)
        addAll(failedChats)
    }
    return buildMap {
        for (id in ids) {
            val head = headById[id]
            val chatRuns = runsByRoot[id].orEmpty()
            val chatWorkers = workersByRoot[id].orEmpty()
            val workingAgents = chatWorkers.count { it.state == MemberState.Working && !it.queued }
            val queuedAgents = chatWorkers.count { it.queued }
            val chatWatches = watchesByChat[id].orEmpty()
            val activeWatches = chatWatches.count {
                !it.view.expired && (it.view.status == WatchStatus.Watching || it.view.status == WatchStatus.Installing)
            }
            val watchAttention = chatWatches.any { it.view.pending > 0 || it.view.renewable }
            val ports = previewsByChat[id].orEmpty().map { it.port }.distinct().sorted()
            val hasScreen = chatRuns.any { it.screen != null }
            val hasTransfer = chatRuns.any { it.ownership.awaitsOwner }
            val state = ChatLiveState(
                running = chatRuns.isNotEmpty() || workingAgents + queuedAgents > 0,
                workingAgents = workingAgents,
                queuedAgents = queuedAgents,
                allocatedAgents = chatWorkers.size,
                previewPorts = ports,
                calls = callsByChat[id].orEmpty().size,
                tasks = tasksByChat[id] ?: 0,
                watches = activeWatches,
                hasScreen = hasScreen,
                hasQuestion = head?.asks == true || id in triggerNeeds,
                needsAttention = callsByChat[id].orEmpty().any { it.state == CallState.AWAITING_OWNER } ||
                    hasTransfer || watchAttention || id in proposalChats,
                failed = id in failedChats,
            )
            if (state.running || state.hasResources || state.needsYou || state.failed) put(id, state)
        }
    }
}

internal fun chatFilterCounts(heads: List<Head>, states: Map<String, ChatLiveState>): Map<ChatFilter, Int> =
    ChatFilter.entries.associateWith { filter -> heads.count { filter.matches(it, states[it.id]) } }
