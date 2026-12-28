package dev.mandel.layer.helm

import java.util.Locale

internal data class MessageHeader(val label: String, val private: Boolean = false)

internal fun messageHeader(agent: AgentLink?, sender: String, channel: String): MessageHeader = when {
    sender == "Helm" -> MessageHeader("Helm")
    channel == "direct" -> MessageHeader("@$sender → " + (agent?.let { "@${it.name}" } ?: "coordinator"), private = true)
    channel == "board" -> MessageHeader("@$sender · Board")
    else -> MessageHeader("@$sender")
}

internal val AgentMessage.badge get() = (if (channel == "direct") "Private" else "Board") + " #$seq"

internal val MemberState.active get() = this == MemberState.Working || this == MemberState.Waiting
internal val GroupSummary.active get() = allocated.any { it.state.active }

internal fun GroupSummary.counts(activeOnly: Boolean = false): String {
    val counts = members.groupingBy { it.state }.eachCount()
    return MemberState.entries.mapNotNull { state ->
        if (activeOnly && !state.active) null else counts[state]?.let { "$it ${state.label}" }
    }.joinToString(" · ")
}

internal data class BoardUsage(val tokens: Long = 0, val spent: Long = 0) {
    val cost get() = String.format(Locale.US, "$%.2f", spent / 1_000_000.0)
    val label get() = String.format(Locale.US, "%,d tokens", tokens) + if (spent >= 5_000) " · $cost" else ""
    operator fun plus(other: BoardUsage) = BoardUsage(tokens + other.tokens, spent + other.spent)
}

internal val Chat.boardUsage get() = BoardUsage(tokensIn + tokensOut, spent)

internal val boardMention = Regex("(?<![a-z0-9_-])@([a-z0-9][a-z0-9_-]{0,23})(?![a-z0-9_-])", RegexOption.IGNORE_CASE)
internal fun mentionSpans(text: String) = boardMention.findAll(text).map { it.range }.toList()

internal val AgentMessage.byline get() = if (senderId == "owner") "You" else "@$sender"
internal fun AgentMessage.preview(): String = "$byline · ${body.trim().replace(Regex("\\s+"), " ")}"

internal val AgentMessage.conversationId get() = if (senderId == "owner") rootId else senderId

internal enum class BoardTab { Agents, Messages }

internal val GroupSummary.agentCount get() = "${members.size} ${if (members.size == 1) "agent" else "agents"}"
internal val GroupSummary.hasSwarm get() = members.any { it.kind == AgentKind.SWARM }

// The owner feed is loaded separately. lastSeq includes direct messages too.
internal val GroupSummary.defaultTab get() =
    if (hasSwarm && lastSeq > 0) BoardTab.Messages else BoardTab.Agents

internal fun GroupSummary.roster(activeOnly: Boolean, queued: Set<String> = emptySet()) =
    allocated.filter { !activeOnly || it.state.active || it.chatId in queued }

internal fun GroupSummary.boardTitle(rootTitle: String?): String {
    if (!hasSwarm) return "Agents"
    return title?.takeIf { it.isNotBlank() && it != rootTitle } ?: "Agents & board"
}
