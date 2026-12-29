package dev.mandel.layer.helm

import dev.mandel.layer.helm.call.CallState
import dev.mandel.layer.helm.call.CallSummary
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class ChatStatusCue(
    val text: String,
    val urgent: Boolean,
)

internal data class MetaSegment(
    val text: String,
    val priority: Int, // higher stays longer when narrow
    val accent: Boolean = false,
    val strong: Boolean = false,
)

internal fun compactTokens(tokens: Long): String {
    if (tokens <= 0L) return ""
    return when {
        tokens < 1_000L -> "$tokens tok"
        tokens < 10_000L -> "${formatTenth(tokens / 1_000.0)}k tok"
        tokens < 1_000_000L -> "${Math.round(tokens / 1_000.0)}k tok"
        tokens < 10_000_000L -> "${formatTenth(tokens / 1_000_000.0)}M tok"
        else -> "${Math.round(tokens / 1_000_000.0)}M tok"
    }
}

private fun formatTenth(v: Double): String {
    val rounded = Math.round(v * 10.0) / 10.0
    return if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString()
    else String.format(Locale.US, "%.1f", rounded)
}

internal fun compactActivity(turns: Int, tools: Int): String? =
    when {
        tools >= turns && tools > 0 -> if (tools == 1) "1 tool" else "$tools tools"
        turns > 0 -> if (turns == 1) "1 turn" else "$turns turns"
        else -> null
    }

internal fun compactAge(createdAt: Long, now: Long): String? {
    val elapsed = now - createdAt
    val hour = 3_600_000L
    val day = 24 * hour
    if (elapsed < hour) return null
    return when {
        elapsed < day -> "${elapsed / hour}h old"
        elapsed < 14 * day -> "${elapsed / day}d old"
        elapsed < 60 * day -> "${elapsed / (7 * day)}w old"
        else -> "${elapsed / (30 * day)}mo old"
    }
}

internal fun compactElapsed(startedAt: Long, now: Long): String? {
    val elapsed = now - startedAt
    if (elapsed < 60_000L) return null
    val mins = elapsed / 60_000L
    return if (mins < 60L) "${mins}m" else "${mins / 60}h ${mins % 60}m"
}

internal fun shortModelName(label: String, modelId: String?, onPhone: Boolean): String? {
    val primary = label.substringBefore(" · ").trim()
    val raw = primary.ifBlank { modelId.orEmpty().trim() }
    if (raw.isBlank() || raw.equals("Auto", ignoreCase = true)) {
        return if (onPhone) "Local" else null
    }
    val lower = raw.lowercase(Locale.US)
    return when {
        "astra" in lower -> "Astra"
        "e4b" in lower -> "E4B"
        "e2b" in lower -> "E2B"
        "opus" in lower -> "Opus"
        "sonnet" in lower -> "Sonnet"
        "haiku" in lower -> "Haiku"
        lower.startsWith("gpt-") -> raw.removePrefix("GPT-").removePrefix("gpt-").take(10)
        lower.startsWith("gemini") -> raw.replace(Regex("(?i)^gemini\\s*"), "Gem ").trim().take(12)
        lower.startsWith("gemma") -> raw.replace(Regex("(?i)^gemma\\s*"), "Gemma ").trim().take(12)
        else -> raw.take(12)
    }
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

internal fun chatStatusCue(
    head: Head,
    jobList: JobList,
    now: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    is24Hour: Boolean = false,
    watches: List<WatchView> = emptyList(),
    call: CallSummary? = null,
): ChatStatusCue? {
    val plansById = jobList.plans.associateBy { it.id }
    val hasAttentionTrigger =
        jobList.triggers.any { t ->
            t.chat == head.id && plansById[t.job]?.canContinue(t) == true
        }
    if (hasAttentionTrigger) {
        return ChatStatusCue("Needs you", urgent = true)
    }
    if (head.hasPendingQuestion) {
        // When summary already starts with "Question · ", Ui accents that prefix so we avoid double emphasis.
        return if (head.summary.startsWith("Question · ")) null else ChatStatusCue("Needs you", urgent = true)
    }
    if (call != null && call.chatId == head.id && call.state != CallState.ENDED) {
        val pending = call.state == CallState.AWAITING_OWNER
        val label = if (pending) "Approve call" else "On call"
        return ChatStatusCue("$label · ${call.displayLabel}", urgent = pending)
    }
    val watching = watches.filter { it.chatId == head.id }
    if (watching.isNotEmpty()) {
        val segment = activitySegments(watching, GroupSummary(), now, is24Hour, zone).single()
        return ChatStatusCue(segment.full, urgent = segment.ready)
    }
    val attached =
        jobList.plans.filter {
            it.active && it.spec.chatId == head.id
        }
    if (attached.isNotEmpty()) {
        return ChatStatusCue(shortRoutineCadence(attached, is24Hour), urgent = false)
    }
    return null
}

internal fun chatMetaSegments(head: Head, cue: ChatStatusCue?, now: Long): List<MetaSegment> = buildList {
    if (head.archivedAt != null) add(MetaSegment("Archived", priority = 6, accent = true))
    val tok = compactTokens(head.totalTokens)
    if (tok.isNotEmpty()) add(MetaSegment(tok, priority = 4))
    compactActivity(head.turns, head.tools)?.let { add(MetaSegment(it, priority = 2)) }
    compactAge(head.createdAt, now)?.let { add(MetaSegment(it, priority = 1)) }
    if (cue != null) {
        add(MetaSegment(cue.text, priority = 5, accent = true, strong = cue.urgent))
    } else {
        shortModelName(head.modelLabel, head.modelId, head.onPhone)?.let { add(MetaSegment(it, priority = 0)) }
    }
}

/** Drops lowest-priority segments whole until the joined string fits within [fits]. */
internal fun fitMetaSegments(segments: List<MetaSegment>, fits: (List<MetaSegment>) -> Boolean): List<MetaSegment> {
    if (segments.isEmpty() || fits(segments)) return segments
    val kept = segments.toMutableList()
    while (kept.size > 1 && !fits(kept)) {
        val drop = kept.minByOrNull { it.priority } ?: break
        kept.remove(drop)
    }
    return kept
}

internal fun sectionSummary(items: List<Head>): String {
    val count = if (items.size == 1) "1 chat" else "${items.size} chats"
    val tok = compactTokens(items.sumOf { it.totalTokens })
    return if (tok.isNotEmpty()) "$count · $tok" else count
}

internal data class ChatSections(val pinned: List<Head>, val recent: List<Head>, val archived: List<Head>)

internal fun chatSections(results: List<Head>, searching: Boolean): ChatSections {
    if (searching) return ChatSections(emptyList(), results, emptyList())
    val (archived, active) = results.partition { it.archivedAt != null }
    val (pinned, recent) = active.partition { it.pinnedAt != null }
    return ChatSections(pinned.sortedByDescending { it.pinnedAt }, recent.sortedByDescending { it.updatedAt },
        archived.sortedByDescending { it.archivedAt })
}
