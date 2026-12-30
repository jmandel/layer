package dev.mandel.layer.helm

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun compactElapsed(startedAt: Long, now: Long): String? {
    val elapsed = now - startedAt
    if (elapsed < 60_000L) return null
    val mins = elapsed / 60_000L
    return if (mins < 60L) "${mins}m" else "${mins / 60}h ${mins % 60}m"
}

internal fun compactTimestamp(
    updatedAt: Long,
    bucket: String?,
    now: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
    is24Hour: Boolean = false,
): String {
    val zdt = Instant.ofEpochMilli(updatedAt).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val timeFmt = DateTimeFormatter.ofPattern(if (is24Hour) "HH:mm" else "h:mm a", Locale.getDefault())
    return when (bucket) {
        "Today", "Yesterday" -> timeFmt.format(zdt)
        "This week" -> DateTimeFormatter.ofPattern("EEE", Locale.getDefault()).format(zdt)
        else -> {
            val date = zdt.toLocalDate()
            when {
                date == today -> timeFmt.format(zdt)
                date.year == today.year -> DateTimeFormatter.ofPattern("MMM d", Locale.getDefault()).format(zdt)
                else -> DateTimeFormatter.ofPattern("MMM ’yy", Locale.getDefault()).format(zdt)
            }
        }
    }
}

internal fun shortRoutineCadence(plans: List<Plan>, is24Hour: Boolean = false): String {
    if (plans.size > 1) return "${plans.size} routines"
    return formatCadence(plans.single().spec, compact = true, is24Hour = is24Hour)
}

internal val CHAT_BUCKETS = listOf("Today", "Yesterday", "This week", "Earlier")

internal fun chatBucket(updatedAt: Long, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): String {
    val date = Instant.ofEpochMilli(updatedAt).atZone(zone).toLocalDate()
    return when {
        !date.isBefore(today) -> "Today"
        date == today.minusDays(1) -> "Yesterday"
        !date.isBefore(today.minusDays(6)) -> "This week"
        else -> "Earlier"
    }
}

internal const val NEEDS_YOU = "Needs you"
internal const val ARCHIVED = "Archived"

internal data class ChatGroup(val title: String, val chats: List<Head>)

/**
 * Home's chats, each once and in the highest group it belongs to: what waits for the owner, what's going on,
 * what's new, what they pinned, then by day. An archived chat comes out only while something in it is live.
 * [held] was unread when the owner opened it, and stays where it was tapped until they go elsewhere.
 */
internal fun chatGroups(
    heads: List<Head>, presence: (Head) -> Presence, held: String? = null,
    today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault(),
): List<ChatGroup> {
    val placed = heads.groupBy { head ->
        val now = presence(head)
        when {
            now == Presence.NeedsYou || now == Presence.Failed -> NEEDS_YOU
            now == Presence.Running -> "Running"
            head.archivedAt != null -> ARCHIVED
            now == Presence.Unread || head.id == held -> "Unread"
            head.pinnedAt != null -> "Pinned"
            else -> chatBucket(head.updatedAt, today, zone)
        }
    }
    val newest = compareByDescending<Head> { it.updatedAt }
    return (listOf(NEEDS_YOU, "Running", "Unread", "Pinned") + CHAT_BUCKETS + ARCHIVED).mapNotNull { title ->
        val order = when (title) {
            NEEDS_YOU -> compareBy(presence).then(newest)
            "Pinned" -> compareByDescending { it.pinnedAt }
            ARCHIVED -> compareByDescending { it.archivedAt }
            else -> newest
        }
        placed[title]?.let { ChatGroup(title, it.sortedWith(order)) }
    }
}
