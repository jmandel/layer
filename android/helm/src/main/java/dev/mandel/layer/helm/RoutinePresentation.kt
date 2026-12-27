package dev.mandel.layer.helm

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
    val bound = (sharedChat ?: spec.chatId)?.takeIf { it.isNotBlank() }
    if (bound != null) return ChatDestination(bound, ChatLinkKind.Bound)
    return source
        .takeIf { it.isNotBlank() && (knownChats == null || it in knownChats) }
        ?.let { ChatDestination(it, ChatLinkKind.Source) }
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
        spec.threadMode == ConversationMode.THIS_CHAT -> if (inOriginChat) "This chat" else "Linked chat"
        spec.chatId != null -> "Linked chat"
        spec.threadMode == ConversationMode.SHARED -> "Shared chat"
        else -> "New chat per run"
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
        ArmState.Inactive -> state.name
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
