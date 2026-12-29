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
