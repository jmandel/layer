package dev.mandel.layer.helm

import java.time.ZoneId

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

internal fun runLogSummary(runs: List<RoutineRun>): String {
    val total = pluralize(runs.size, "run")
    val failed = runs.count { it.failed }
    return if (failed > 0) "$total · $failed failed" else total
}

/** When it runs next by itself, if that's known. */
internal val Plan.nextDue: Long? get() = when {
    spec.phased -> timeoutAt
    notification != null -> null
    else -> next
}?.takeIf { it > 0 }

/** Who has the screen in the runs that routines started, their agents' too. Every other handoff is its chat's to tell. */
internal fun routineHandoffs(runs: Map<String, Run>): Map<String, ScreenOwnership> =
    runs.filterValues { it.routineId != null || runs[it.rootId]?.routineId != null }.mapValues { it.value.ownership }

/** A time in the middle of a line, where its own separator would be read as the line's. */
private fun inlineTime(at: Long, now: Long, zone: ZoneId, is24Hour: Boolean) = formatHumanTime(at, now, zone, is24Hour)
    .replace("Tomorrow", "tomorrow").replace("Yesterday", "yesterday").replace(" · ", " ")

/** A routine that goes on: when it runs next, and what came of it last. How often it does is in its own pane. */
internal fun activeLine(p: Plan, last: RoutineRun?, now: Long, zone: ZoneId = ZoneId.systemDefault(), is24Hour: Boolean = false): String {
    if (p.spec.phased && p.armState != ArmState.Armed) return p.phaseStatus(now, is24Hour)
    val due = p.nextDue
    return listOfNotNull(when {
        due != null -> "Next ${inlineTime(due, now, zone, is24Hour)}"
        p.notification != null -> "On notification"
        else -> formatCadence(p.spec, is24Hour = is24Hour)
    }, last?.line).joinToString(" · ")
}

/** A routine that's over: since when, and what came of it. */
internal fun endedLine(p: Plan, last: RoutineRun?, now: Long, zone: ZoneId = ZoneId.systemDefault(), is24Hour: Boolean = false): String =
    if (last == null) listOfNotNull("Ended", p.reason?.let(::friendlyRoutineReason)).joinToString(" · ")
    else "Ended ${formatHumanTime(last.at, now, zone, is24Hour).substringBefore(" · ").replace("Yesterday", "yesterday")} · ${last.line}"

/** A routine that doesn't go on by itself: why, or else how often it did. */
internal fun planStatus(p: Plan, issue: Attention?, access: Boolean, is24Hour: Boolean = false): String {
    val reason = p.reason ?: issue?.reason ?: when {
        p.active && p.requiresExactAlarm && !access -> "Grant alarm access"
        p.state == JobState.Paused && p.failures >= 3 -> "Paused after ${p.failures} failures"
        else -> null
    } ?: return "${p.state.label} · ${formatCadence(p.spec, is24Hour = is24Hour)}"
    return if (p.spec.phased && p.activePhase != null) "[${p.activePhase}] ${friendlyRoutineReason(reason)}" else friendlyRoutineReason(reason)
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
) {
    val job get() = trigger?.job ?: record?.job.orEmpty()
    /** Its routine's, as it was then. */
    val name get() = trigger?.name ?: record?.name ?: "Routine"
    val line get() = if (state.isBlank()) outcome else "$state: $outcome"
    /** It went wrong, whether or not the owner has dealt with that since. */
    val failed get() = presence == Presence.Failed || record?.result?.kind == ResultKind.Failed
    val missed get() = record?.result?.kind == ResultKind.Missed
}

/** The runs of one routine, with those in a row that failed the same way as one. */
internal fun routineTimeline(triggers: List<Occurrence>, records: List<Record>): List<Repeated<RoutineRun>> =
    routineRuns(triggers, records).joinRepeats { a, b -> a.presence == Presence.Failed && b.presence == a.presence && a.outcome == b.outcome }

/** A trigger and the log of its run share an id. Together they're one line. Newest first. */
internal fun routineRuns(triggers: List<Occurrence>, records: List<Record>): List<RoutineRun> {
    val logs = records.associateBy { it.id }
    val triggered = triggers.mapTo(mutableSetOf()) { it.id }
    fun line(text: String) = text.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty).orEmpty()
    val runs = triggers.map { t ->
        val log = logs[t.id]
        val said = line(t.summary).ifEmpty { line(log?.result?.text.orEmpty()) }
        RoutineRun(t.id, t.updated, said.ifEmpty { triggerStateLabel(t.state) },
            if (t.state == TriggerState.Resolved || said.isEmpty()) "" else triggerStateLabel(t.state),
            t.need ?: if (t.state.executing) Presence.Running else Presence.Idle, t, log, muted = t.state.closed && t.quiet)
    } + records.filter { it.id !in triggered }.map { r ->
        val said = line(r.result.text)
        RoutineRun(r.id, r.at, said.ifEmpty { r.result.kind.label }, if (r.result.kind == ResultKind.Success || said.isEmpty()) "" else r.result.kind.label,
            when (r.result.kind) {
                ResultKind.Failed -> Presence.Failed
                ResultKind.Running -> Presence.Running
                else -> Presence.Idle
            }, record = r, muted = r.quiet)
    }
    return runs.sortedByDescending { it.at }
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
