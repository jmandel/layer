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
    due = due.takeIf { on is WatchTrigger.Timer }))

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
internal data class Need(val key: String, val title: String, val detail: String, val target: NeedTarget, val id: String = "", val trigger: RoutineDetail.Trigger? = null)
internal data class PastRun(val at: Long, val failed: Boolean)
internal data class HorizonTick(val fraction: Float, val failed: Boolean)

internal data class Deck(
    val ready: Boolean = false, val firstRun: Boolean = false, val units: List<WorkUnit> = emptyList(),
    val needs: List<Need> = emptyList(), val wakes: List<Wake> = emptyList(), val listening: Int = 0,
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
    fun add(key: String, title: String, detail: String, target: NeedTarget, id: String = "", trigger: RoutineDetail.Trigger? = null) {
        needs.putIfAbsent(key, Need(key, title, detail, target, id, trigger))
    }
    fun chat(id: String, detail: String) =
        add("chat/$id", data.titles[id] ?: "Chat", detail, NeedTarget.Chat, id)
    fun trigger(t: Occurrence) = add(t.chat?.let { "chat/$it" } ?: "trigger/${t.id}", t.name,
        t.summary.ifBlank { if (t.state == TriggerState.NeedsOwner) "Needs your decision" else "Routine needs review" },
        NeedTarget.Job, t.job, RoutineDetail.Trigger(t.id))

    for (call in calls) if (call.state == CallState.AWAITING_OWNER)
        chat(call.chatId, "Approve call · ${call.displayLabel}")
    data.handoffs.forEach { chat(it, "Return control or retry") }
    for (head in inventory.orEmpty()) if (head.hasPendingQuestion) {
        val question = head.summary.removePrefix("Question · ").ifBlank { "Question for you" }
        add("chat/${head.id}", question, "${head.title} · Question", NeedTarget.Chat, head.id)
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
    data.needsOwner.filter { it.state != TriggerState.NeedsOwner }.forEach(::trigger)
    for (issue in data.issues) {
        if (issue.source.isNotEmpty()) chat(issue.source, friendlyRoutineReason(issue.reason))
        else add("issue/${issue.id}", "Delivery", friendlyRoutineReason(issue.reason), NeedTarget.Routines)
    }
    for (p in data.attention) {
        val reason = p.reason ?: jobs.issues.find { it.id == p.id }?.reason
        add("job/${p.id}", p.spec.name, reason?.let(::friendlyRoutineReason) ?: "Paused after repeated failures",
            NeedTarget.Job, p.id)
    }
    for ((w) in watches) if (w.renewable) chat(w.chatId, "${w.purpose} · Watch expired")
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
    val needs = attention(data)
    val recent = routines.runs24h
    val lanes = (recent.keys.mapNotNull(plans::get) + wakes.mapNotNull { plans[it.job] } + armed)
        .distinctBy { it.id }.take(4)
    Deck(ready = true, firstRun = heads.isEmpty() && jobs.plans.isEmpty() && jobs.pending.isEmpty() &&
        jobs.history.isEmpty() && jobs.triggers.isEmpty() && units.isEmpty() && needs.isEmpty() &&
        !activity.hasHistory && routines.counts7d.total == 0,
        units = units, needs = needs, wakes = wakes, listening = armed.count { it.notification != null },
        health = health, activity = activity, routines = routines, lanes = lanes,
        active = jobs.plans.count { it.active }, paused = jobs.plans.count { it.state == JobState.Paused })
}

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
        unit.calls.forEach { elapsed(it.startedAt) }
        unit.tasks.forEach { elapsed(it.started) }
        unit.previews.forEach { consider(it.expiresAt) }
        unit.watches.forEach { it.view.due?.let(::consider) }
    }
    for (wake in deck.wakes) {
        consider(wake.at)
        consider(wake.at - HALF_WINDOW)
    }
    deck.routines.runs24h.values.forEach { runs -> runs.forEach { consider(it.at + HALF_WINDOW + 1) } }
    if (!deck.firstRun) consider(currentHour(now) + HOUR)
    return next
}

internal enum class ChatFilter(val label: String, val emptyLabel: String) {
    All("All", "No chats"),
    Running("Running", "No running chats"),
    Resources("Resources", "No chats with live resources"),
    Questions("Questions", "No chats with outstanding questions"),
}

internal enum class IndicatorTone { Primary, Attention, Neutral }

internal data class ChatIndicator(val label: String, val tone: IndicatorTone)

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
    val tasks: Int = 0,
    val calls: Int = 0,
) {
    val hasResources: Boolean
        get() = calls > 0 || tasks > 0 || previewPorts.isNotEmpty() || watches > 0 || hasScreen || allocatedAgents > 0
    val hasOutstandingQuestion: Boolean
        get() = hasQuestion || needsAttention

    val indicators: List<ChatIndicator>
        get() = buildList {
            if (workingAgents > 0) add(ChatIndicator("$workingAgents/${AgentPolicy.MAX_RUNNING}", IndicatorTone.Primary))
            else if (running) add(ChatIndicator("Running", IndicatorTone.Primary))
            if (hasQuestion) add(ChatIndicator("Question", IndicatorTone.Attention))
            else if (needsAttention) add(ChatIndicator("Needs you", IndicatorTone.Attention))
            if (calls > 0) add(ChatIndicator(if (calls == 1) "Call" else "$calls calls", IndicatorTone.Primary))
            if (tasks > 0) add(ChatIndicator(if (tasks == 1) "1 task" else "$tasks tasks", IndicatorTone.Neutral))
            when (previewPorts.size) {
                0 -> Unit
                1 -> add(ChatIndicator(":${previewPorts.single()}", IndicatorTone.Neutral))
                else -> add(ChatIndicator("${previewPorts.size} live", IndicatorTone.Neutral))
            }
            if (watches > 0) add(ChatIndicator(if (watches == 1) "Watch" else "$watches watches", IndicatorTone.Neutral))
            if (hasScreen) add(ChatIndicator("Screen", IndicatorTone.Primary))
            if (!running && allocatedAgents > 0) add(ChatIndicator("$allocatedAgents agents", IndicatorTone.Neutral))
        }

    fun matches(filter: ChatFilter): Boolean = when (filter) {
        ChatFilter.All -> true
        ChatFilter.Running -> running
        ChatFilter.Resources -> hasResources
        ChatFilter.Questions -> hasOutstandingQuestion
    }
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
    val triggerNeeds = jobs.triggers.filter { it.chat != null && (it.state == TriggerState.NeedsOwner || it.state == TriggerState.Unresolved) }
        .mapNotNull { it.chat }.toSet()
    val issueChats = jobs.issues.mapNotNull { it.source.takeIf(String::isNotEmpty) }.toSet()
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
            val hasTransfer = chatRuns.any { it.ownership is ScreenOwnership.Transfer }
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
                hasQuestion = head?.hasPendingQuestion == true || id in triggerNeeds,
                needsAttention = callsByChat[id].orEmpty().any { it.state == CallState.AWAITING_OWNER } ||
                    hasTransfer || watchAttention || id in issueChats || id in proposalChats,
            )
            if (state.running || state.hasResources || state.hasOutstandingQuestion) put(id, state)
        }
    }
}

internal fun chatFilterCounts(heads: List<Head>, states: Map<String, ChatLiveState>): Map<ChatFilter, Int> {
    val activeHeads = heads.filter { it.archivedAt == null }
    return ChatFilter.entries.associateWith { filter ->
        if (filter == ChatFilter.All) activeHeads.size
        else activeHeads.count { states[it.id]?.matches(filter) == true }
    }
}
