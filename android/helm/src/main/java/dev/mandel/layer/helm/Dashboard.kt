package dev.mandel.layer.helm

internal data class Dashboard(
    val titles: Map<String, String>,
    val proposals: List<Proposal>,
    val issues: List<Attention>,
    val handoffs: List<String>,
    val attention: List<Plan>,
    val watching: List<WatchView>,
    val running: List<Plan>,
    val ended: List<Plan>,
    val active: List<Plan>,
    val paused: List<Plan>,
    val needsOwner: List<Occurrence>,
    val open: List<Occurrence>,
    val recent: List<List<Occurrence>>,
    val runs: List<List<Record>>
) {
    val needsAttention
        get() = needsOwner.isNotEmpty() || proposals.isNotEmpty() || issues.isNotEmpty() || handoffs.isNotEmpty() || attention.isNotEmpty()

    val empty
        get() =
            open.isEmpty() &&
                recent.isEmpty() &&
                !needsAttention &&
                watching.isEmpty() &&
                running.isEmpty() &&
                ended.isEmpty() &&
                active.isEmpty() &&
                paused.isEmpty() &&
                runs.isEmpty()
}

internal fun dashboard(
    list: JobList,
    heads: List<Head>,
    ownership: Map<String, ScreenOwnership>,
    access: Boolean,
    term: String,
    now: Long,
    feed: List<Record> = list.history,
    watches: List<WatchView> = emptyList(),
): Dashboard {
    val chats = heads.associateBy { it.id }
    fun matches(value: String?) = term.isBlank() || value?.contains(term, true) == true
    fun matchesChat(id: String) = matches(chats[id]?.title)
    fun matchesPlan(p: Plan) = matches(p.spec.json) || matches(p.spec.label) || matchesChat(p.source)
    val issues = list.issues.associateBy { it.id }
    val plans =
        list.plans.filter {
            (matchesPlan(it) || matches(it.reason))
        }
    val planIds = plans.mapTo(mutableSetOf()) { it.id }
    val (running, idle) = plans.partition { it.id in list.running }
    val (ended, remaining) = idle.partition { it.state == JobState.Finished }
    val (attention, routines) =
        remaining.partition {
            it.id in issues ||
                it.reason != null ||
                it.active && it.requiresExactAlarm && !access ||
                it.state == JobState.Paused && it.failures >= 3
        }
    val occurrences = list.triggers.filter { matches(it.name) || matches(it.summary) || matches(it.state.name) || it.job in planIds }
    val zone = java.time.ZoneId.systemDefault()
    val recent =
        occurrences
            .filter { it.state.closed }
            .groupBy {
                val day = java.time.Instant.ofEpochMilli(it.updated).atZone(zone).toLocalDate()
                if (it.state == TriggerState.Resolved && it.chat == null && it.quiet) it.job to day else it.id to null
            }
            .values
            .toList()
    val groups = mutableListOf<MutableList<Record>>()
    for (r in feed) {
        if (r.quiet && groups.lastOrNull()?.last()?.quiet == true) groups.last().add(r) else groups.add(mutableListOf(r))
    }
    return Dashboard(
        heads.associate { it.id to it.title },
        list.pending.filter { matchesPlan(it.plan) },
        list.issues.filter { issue -> list.plans.none { it.id == issue.id } && (matches(issue.reason) || matchesChat(issue.source)) },
        ownership
            .filter { (id, state) ->
                (state is ScreenOwnership.OnPhone || state is ScreenOwnership.RecoveryRequired) && (matchesChat(id) || matches(state.pkg))
            }
            .keys
            .toList(),
        attention,
        watches.filter { matches(it.purpose) || matchesChat(it.chatId) || matches(it.chatId) },
        running,
        ended,
        routines
            .filter { it.active || it.state == JobState.Claimed }
            .sortedWith(
                compareBy<Plan> { if (it.notification == null) it.next else Long.MAX_VALUE }
                    .thenBy { it.notification?.packageName }
                    .thenBy { it.spec.name }),
        routines.filter { it.state == JobState.Paused },
        occurrences.filter { it.state.attention },
        occurrences.filter { !it.state.attention && !it.state.closed },
        recent,
        groups)
}
