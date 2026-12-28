package dev.mandel.layer.helm

import java.util.Locale

internal val MemberState.active get() = this == MemberState.Working || this == MemberState.Waiting
internal val GroupSummary.active get() = members.any { it.state.active }

internal fun GroupSummary.counts(activeOnly: Boolean = false): String {
    val counts = members.groupingBy { it.state }.eachCount()
    return MemberState.entries.mapNotNull { state ->
        if (activeOnly && !state.active) null else counts[state]?.let { "$it ${state.name.lowercase()}" }
    }.joinToString(" · ")
}

internal data class BoardUsage(val tokens: Long = 0, val spent: Long = 0) {
    val cost get() = String.format(Locale.US, "$%.2f", spent / 1_000_000.0)
    val label get() = String.format(Locale.US, "%,d tokens · %s", tokens, cost)
    operator fun plus(other: BoardUsage) = BoardUsage(tokens + other.tokens, spent + other.spent)
}

internal val Chat.boardUsage get() = BoardUsage(tokensIn + tokensOut, spent)

internal val boardMention = Regex("(?<![a-z0-9_-])@([a-z0-9][a-z0-9_-]{0,23})(?![a-z0-9_-])", RegexOption.IGNORE_CASE)
internal fun mentionSpans(text: String) = boardMention.findAll(text).map { it.range }.toList()

internal val AgentMessage.byline get() = if (senderId == "owner") "You" else "@$sender"
internal fun AgentMessage.preview(): String = "$byline · ${body.trim().replace(Regex("\\s+"), " ")}"

internal val AgentMessage.conversationId get() = if (senderId == "owner") rootId else senderId

internal fun GroupSummary.boardTitle(rootTitle: String?, companion: Boolean): String {
    val custom = title?.takeIf { it.isNotBlank() && it != rootTitle }
    return custom ?: if (companion) "Swarm Board" else rootTitle ?: "Board"
}
