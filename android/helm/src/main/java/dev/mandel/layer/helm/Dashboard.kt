package dev.mandel.layer.helm

internal data class Dashboard(
    val titles: Map<String, String>,
    val proposals: List<Proposal>,
    val issues: List<Attention>,
    val handoffs: List<String>,
    val attention: List<Plan>,
    val waits: List<Plan>,
    val active: List<Plan>,
    val paused: List<Plan>,
    val archive: List<Head>,
    val runs: List<List<Record>>
) {
    val needsAttention
        get() = proposals.isNotEmpty() || issues.isNotEmpty() || handoffs.isNotEmpty() || attention.isNotEmpty()

    val empty
        get() = !needsAttention && waits.isEmpty() && active.isEmpty() && paused.isEmpty() && archive.isEmpty() && runs.isEmpty()
}

internal fun dashboard(
    list: JobList,
    heads: List<Head>,
    ownership: Map<String, ScreenOwnership>,
    access: Boolean,
    term: String,
    now: Long,
    feed: List<Record> = list.history
): Dashboard {
    val chats = heads.associateBy { it.id }
    fun matches(value: String?) = term.isBlank() || value?.contains(term, true) == true
    fun matchesChat(id: String) = matches(chats[id]?.title)
    fun matchesPlan(p: Plan) = matches(p.spec.json) || matches(p.spec.label) || matchesChat(p.source)
    val issues = list.issues.associateBy { it.id }
    val plans =
        list.plans.filter {
            (it.spec.waitHop == 0 || it.deadline > now && it.state != JobState.Finished) && (matchesPlan(it) || matches(it.reason))
        }
    val planIds = plans.mapTo(mutableSetOf()) { it.id }
    val (attention, others) =
        plans.partition { it.id in issues || it.reason != null || it.failures > 0 || it.active && it.requiresExactAlarm && !access }
    val routines = others.filter { it.spec.waitHop == 0 }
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
        others
            .filter { it.spec.waitHop > 0 && it.deadline > now && it.state != JobState.Finished }
            .sortedBy { if (it.next > 0) it.next else it.deadline },
        routines
            .filter { it.active }
            .sortedWith(
                compareBy<Plan> { if (it.notification == null) it.next else Long.MAX_VALUE }
                    .thenBy { it.notification?.packageName }
                    .thenBy { it.spec.name }),
        routines.filter { it.state == JobState.Paused },
        heads.filter { !it.personal && (matches(it.title) || matches(it.summary) || it.originRoutineId in planIds) },
        groups)
}
