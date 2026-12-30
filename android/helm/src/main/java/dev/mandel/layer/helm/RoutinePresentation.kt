package dev.mandel.layer.helm

internal val JobState.label get() = when (this) {
    JobState.Claimed -> "Running"
    JobState.Finished -> "Ended"
    else -> name
}

internal enum class ChatLinkKind { Bound, Source }

internal data class ChatDestination(
    val id: String,
    val kind: ChatLinkKind,
) {
    val actionLabel: String
        get() = if (kind == ChatLinkKind.Bound) "Open chat" else "Open source chat"
}

/** Single authoritative chat destination resolver for routine overview, detail, and cards. */
internal fun Plan.chatDestination(knownChats: Set<String>? = null): ChatDestination? {
    if (reason == "Linked chat deleted") return null
    if (spec.prompt == null) return null
    return source
        .takeIf { it.isNotBlank() && (knownChats == null || it in knownChats) }
        ?.let { ChatDestination(it, if (spec.chatId == it) ChatLinkKind.Bound else ChatLinkKind.Source) }
}

/** Suppresses duplicate record-level "Open chat" links when they point to the header's destination. */
internal fun distinctRecordChat(recordChat: String?, headerDestination: ChatDestination?): String? =
    recordChat?.takeIf { it.isNotBlank() && it != headerDestination?.id }

internal fun runLogSummary(records: List<Record>): String {
    val total = pluralize(records.size, "run")
    val failed = records.count { it.result.kind == ResultKind.Failed }
    return if (failed > 0) "$total · $failed failed" else total
}

/** One line per outcome, however many runs in a row had it. [runs] go from newest to oldest. */
internal data class Repeated<T>(val runs: List<T>) {
    val latest get() = runs.first()
    val count get() = runs.size
}

/** Joins neighbors that [same] can't tell apart, when nothing else happened between them. */
internal fun <T> List<T>.joinRepeats(same: (T, T) -> Boolean): List<Repeated<T>> {
    val out = mutableListOf<MutableList<T>>()
    for (item in this) {
        val last = out.lastOrNull()
        if (last != null && same(last.last(), item)) last += item else out += mutableListOf(item)
    }
    return out.map { Repeated(it) }
}

/** What waits on the owner, with a routine's run of the same failure as one. [all] is every trigger, newest first. */
internal fun joinFailures(rows: List<Occurrence>, all: List<Occurrence>): List<Repeated<Occurrence>> {
    val kept = rows.mapTo(mutableSetOf()) { it.id }
    val order = rows.withIndex().associate { it.value.id to it.index }
    return (all + rows.filter { row -> all.none { it.id == row.id } }).groupBy { it.job }.values
        .flatMap { it.joinRepeats { a, b -> a.state == TriggerState.Failed && b.state == a.state && a.needDetail == b.needDetail && a.id in kept && b.id in kept } }
        .filter { it.latest.id in kept }
        .sortedBy { order.getValue(it.latest.id) }
}

/** A run of a routine: what came of it, when, and where the rest is. */
internal data class RoutineRun(
    val id: String, val at: Long, val outcome: String, val state: String, val presence: Presence,
    val trigger: Occurrence? = null, val record: Record? = null, val muted: Boolean = false,
)

/** A trigger and the log of its run share an id. Together they're one line. Newest first. */
internal fun routineTimeline(triggers: List<Occurrence>, records: List<Record>): List<Repeated<RoutineRun>> {
    val logs = records.associateBy { it.id }
    fun line(text: String) = text.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty).orEmpty()
    val runs = triggers.map { t ->
        val log = logs[t.id]
        val said = line(t.summary).ifEmpty { line(log?.result?.text.orEmpty()) }
        RoutineRun(t.id, t.updated, said.ifEmpty { triggerStateLabel(t.state) },
            if (t.state == TriggerState.Resolved || said.isEmpty()) "" else triggerStateLabel(t.state),
            t.need ?: if (t.state.executing) Presence.Running else Presence.Idle, t, log, muted = t.state.closed && t.quiet)
    } + records.filter { r -> triggers.none { it.id == r.id } }.map { r ->
        val said = line(r.result.text)
        RoutineRun(r.id, r.at, said.ifEmpty { r.result.kind.label }, if (r.result.kind == ResultKind.Success || said.isEmpty()) "" else r.result.kind.label,
            when (r.result.kind) {
                ResultKind.Failed -> Presence.Failed
                ResultKind.Running -> Presence.Running
                else -> Presence.Idle
            }, record = r, muted = r.quiet)
    }
    return runs.sortedByDescending { it.at }.joinRepeats { a, b -> a.presence == Presence.Failed && b.presence == a.presence && a.outcome == b.outcome }
}

internal val ResultKind.label get() = when (this) {
    ResultKind.Success -> "Done"
    else -> name
}

/** How a routine stands with the owner. [claimed] is whether it runs now. */
internal fun Plan.presence(claimed: Boolean, issue: Attention?, access: Boolean): Presence = when {
    claimed || state == JobState.Claimed -> Presence.Running
    active && requiresExactAlarm && !access -> Presence.NeedsYou
    reason != null || issue != null || state == JobState.Failed || state == JobState.Paused && failures >= 3 -> Presence.Failed
    active -> Presence.Armed
    else -> Presence.Idle
}

internal fun triggerStateLabel(state: TriggerState): String =
    when (state) {
        TriggerState.NeedsOwner -> "Needs you"
        TriggerState.Triaging -> "Checking"
        else -> state.name
    }

internal fun triggerEventLabel(kind: String): String =
    when (kind) {
        "NeedsOwner" -> "Needs you"
        "Triaging" -> "Checking"
        "Escalated" -> "Handed to agent"
        else -> kind
    }

internal fun routineThreadLabel(spec: JobSpec, inOriginChat: Boolean = false): String =
    when {
        spec.threadMode == ConversationMode.NEW_CHAT -> "New chat per run"
        spec.chatId != null -> if (inOriginChat) "This chat" else "Linked chat"
        else -> ""
    }

internal fun friendlyRoutineReason(reason: String): String =
    when (reason) {
        "Review conversation mode" -> "Review chat settings"
        else -> reason
    }

internal fun Plan.phaseStatus(now: Long, is24Hour: Boolean): String {
    val status = when (armState) {
        ArmState.Claimed -> "Running"
        ArmState.AwaitingOwner -> "Needs your input"
        ArmState.Inactive -> state.label
        else -> buildList {
            notification?.let { add("Notification from ${it.packageName}") }
            timeoutAt?.let {
                val time = formatHumanTime(it, now, is24Hour = is24Hour)
                add(if (notification == null) "Next check $time" else "timeout $time")
            }
        }.joinToString(" or ")
    }
    return "[$activePhase] $status"
}

internal fun PhaseTransition.description() = when {
    from == null -> "Started in $to"
    from != to -> "$from → $to"
    else -> "$to · $cause"
}

internal data class TriggerFinding(
    val seq: Int,
    val at: Long,
    val kind: String,
    val headline: String,
    val fields: List<Pair<String, String>> = emptyList(),
)

private val FINDING_PRIMARY_KEYS = listOf("outcome", "finding", "question", "reason", "status", "summary", "message")
private val FINDING_KINDS = setOf("Update", "Resolved", "NeedsOwner", "Failed", "Unresolved")
private val CAMEL_BOUNDARY = Regex("([a-z0-9])([A-Z])")

internal fun humanizeFieldKey(key: String): String {
    val spaced = key.replace('_', ' ').replace('-', ' ').replace(CAMEL_BOUNDARY, "$1 $2").trim().lowercase()
    return spaced.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
}

internal fun formatFieldValue(v: Any?): String = when (v) {
    null, org.json.JSONObject.NULL -> ""
    is org.json.JSONArray -> List(v.length()) { formatFieldValue(v.opt(it)) }.filter { it.isNotBlank() }.joinToString(", ")
    is org.json.JSONObject -> {
        val parts = mutableListOf<String>()
        val it = v.keys()
        while (it.hasNext()) {
            val k = it.next()
            val formatted = formatFieldValue(v.opt(k))
            if (formatted.isNotBlank()) parts += "${humanizeFieldKey(k)}: $formatted"
        }
        parts.joinToString(" · ")
    }
    else -> v.toString().trim()
}

/** Extracts clean, human-readable findings/results from a trigger's event stream (no raw JSON dumps). */
internal fun extractTriggerFindings(events: List<TriggerEvent>): List<TriggerFinding> {
    val out = mutableListOf<TriggerFinding>()
    for (e in events) {
        if (e.seq == 1 || e.kind !in FINDING_KINDS) continue
        val raw = e.data?.trim().orEmpty()
        if (raw.isEmpty()) continue
        val obj = runCatching { org.json.JSONObject(raw) }.getOrNull()
        if (obj == null) {
            out += TriggerFinding(e.seq, e.at, e.kind, raw)
            continue
        }
        val primaryKey = FINDING_PRIMARY_KEYS.firstOrNull { key ->
            (obj.opt(key) as? String)?.isNotBlank() == true
        }
        val headline = primaryKey?.let { obj.optString(it).trim() }.orEmpty()
        val fields = mutableListOf<Pair<String, String>>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k == primaryKey) continue
            val value = formatFieldValue(obj.opt(k))
            if (value.isNotBlank()) fields += humanizeFieldKey(k) to value
        }
        if (headline.isNotBlank() || fields.isNotEmpty()) {
            out += TriggerFinding(e.seq, e.at, e.kind, headline, fields)
        }
    }
    return out
}

/** Full untruncated primary outcome text for a trigger, falling back to its stored summary. */
internal fun triggerFullSummary(t: Occurrence, events: List<TriggerEvent>): String {
    val last = extractTriggerFindings(events).lastOrNull { it.headline.isNotBlank() }
    return last?.headline?.takeIf { it.isNotBlank() } ?: t.summary
}
