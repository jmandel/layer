package dev.mandel.layer.helm

/** Home's Routines. Each routine is in one section, and what waits for the owner is there once. */
internal data class Dashboard(
    val titles: Map<String, String>,
    val proposals: List<Proposal>,
    val issues: List<Attention>,
    val handoffs: List<String>,
    /** Triggers with a question, or that failed while their routine goes on. */
    val needsOwner: List<Occurrence>,
    /** Routines that can't go on by themselves. */
    val attention: List<Plan>,
    /** Watches that are over, with something left to do about them. */
    val watchIssues: List<WatchView>,
    /** What runs now, then what's due next, then what listens. */
    val active: List<Plan>,
    val watching: List<WatchView>,
    val paused: List<Plan>,
    val ended: List<Plan>,
    /** Every run that a search finds, newest first. Empty without one. */
    val results: List<RoutineRun>,
    /** The last few finished runs of each routine, newest first. */
    val lately: Map<String, List<RoutineRun>>,
) {
    val needsAttention
        get() = needsOwner.isNotEmpty() || proposals.isNotEmpty() || issues.isNotEmpty() || handoffs.isNotEmpty() ||
            attention.isNotEmpty() || watchIssues.isNotEmpty()

    val empty
        get() = !needsAttention && active.isEmpty() && watching.isEmpty() && paused.isEmpty() && ended.isEmpty() && results.isEmpty()
}

/**
 * [ownership] is of the runs whose handoffs belong here. [feed] is as much of the run log as a search has read, and has
 * the runs of deleted routines too.
 */
internal fun dashboard(
    list: JobList,
    heads: List<Head>,
    ownership: Map<String, ScreenOwnership>,
    access: Boolean,
    term: String,
    now: Long,
    feed: List<Record> = emptyList(),
    watches: List<WatchView> = emptyList(),
): Dashboard {
    val chats = heads.associateBy { it.id }
    fun matches(value: String?) = term.isBlank() || value?.contains(term, true) == true
    fun matchesChat(id: String) = matches(chats[id]?.title)
    fun matchesPlan(p: Plan) = matches(p.spec.json) || matches(p.spec.label) || matchesChat(p.source)
    val issues = list.issues.mapTo(mutableSetOf()) { it.id }
    val plans = list.plans.filter { matchesPlan(it) || matches(it.reason) }
    val planIds = plans.mapTo(mutableSetOf()) { it.id }
    val (running, idle) = plans.partition { it.id in list.running || it.state == JobState.Claimed }
    val (over, going) = idle.partition { it.state.terminal }
    val (attention, routines) = going.partition {
        it.id in issues || it.reason != null || it.active && it.requiresExactAlarm && !access ||
            it.state == JobState.Paused && it.failures >= 3
    }
    val stuck = attention.mapTo(mutableSetOf()) { it.id }
    val occurrences = list.triggers.filter { matches(it.name) || matches(it.summary) || matches(it.state.name) || it.job in planIds }
    // A routine that's stuck says why in its own row, so the failure that got it there isn't said again.
    val needsOwner = occurrences.filter { it.state.attention && !(it.state == TriggerState.Failed && it.job in stuck) }
    val waiting = needsOwner.mapTo(mutableSetOf()) { it.job }
    val lately = routineRuns(list.triggers, list.history).filter { it.presence != Presence.Running }
        .groupBy { it.job }.mapValues { it.value.take(8) }
    val (watching, watchIssues) = watches
        .filter { it.on != WatchTrigger.TaskExit && (matches(it.purpose) || matchesChat(it.chatId) || matches(it.chatId)) }
        .partition { it.healthy }
    val found = feed.mapTo(mutableSetOf()) { it.id }
    return Dashboard(
        titles = heads.associate { it.id to it.title },
        proposals = list.pending.filter { matchesPlan(it.plan) },
        issues = list.issues.filter { issue -> list.plans.none { it.id == issue.id } && (matches(issue.reason) || matchesChat(issue.source)) },
        handoffs = ownership.filter { (id, state) ->
            state.awaitsOwner && (matchesChat(id) || matches((state as? ScreenOwnership.Transfer)?.pkg))
        }.keys.toList(),
        needsOwner = needsOwner,
        attention = attention,
        watchIssues = watchIssues,
        active = running.sortedBy { it.spec.name } + routines.filter { it.active }.sortedWith(
            compareBy<Plan> { it.nextDue ?: Long.MAX_VALUE }.thenBy { it.notification?.packageName }.thenBy { it.spec.name }),
        watching = watching.sortedBy { it.expiresAt },
        paused = routines.filter { it.state == JobState.Paused },
        // One that failed for good is over once the owner has dealt with the failure.
        ended = over.filter { it.id !in waiting }.sortedByDescending { lately[it.id]?.firstOrNull()?.at ?: 0 },
        results = if (term.isBlank()) emptyList() else {
            val known = occurrences.mapTo(mutableSetOf()) { it.id }
            routineRuns(list.triggers.filter { it.id in known || it.id in found }, feed)
        },
        lately = lately,
    )
}
