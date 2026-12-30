package dev.mandel.layer.helm

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

internal fun formatClockTime(
    at: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    is24Hour: Boolean = false,
): String {
    val zdt = Instant.ofEpochMilli(at).atZone(zone)
    val pattern = if (is24Hour) "HH:mm" else if (zdt.minute == 0) "h a" else "h:mm a"
    return DateTimeFormatter.ofPattern(pattern, Locale.getDefault()).format(zdt)
}

internal fun formatLocalClock(
    time: LocalTime,
    is24Hour: Boolean = false,
): String {
    val pattern = if (is24Hour) "HH:mm" else if (time.minute == 0) "h a" else "h:mm a"
    return DateTimeFormatter.ofPattern(pattern, Locale.getDefault()).format(time)
}

/** Human-friendly timestamp honoring 12/24-hour preference without noisy seconds or timezone. */
internal fun formatHumanTime(
    at: Long,
    now: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
    is24Hour: Boolean = false,
): String {
    val zdt = Instant.ofEpochMilli(at).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val date = zdt.toLocalDate()
    val time = formatClockTime(at, zone, is24Hour)
    val days = ChronoUnit.DAYS.between(today, date)
    return when {
        days == 0L -> time
        days == 1L -> "Tomorrow · $time"
        days == -1L -> "Yesterday · $time"
        days in -6L..6L -> DateTimeFormatter.ofPattern("EEE", Locale.getDefault()).format(zdt) + " · $time"
        date.year == today.year -> DateTimeFormatter.ofPattern("MMM d", Locale.getDefault()).format(zdt) + " · $time"
        else -> DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.getDefault()).format(zdt) + " · $time"
    }
}

/** Precise diagnostic timestamp with seconds and timezone for expanded operational timelines. */
internal fun formatDiagnosticTime(
    at: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    is24Hour: Boolean = false,
): String {
    val zdt = Instant.ofEpochMilli(at).atZone(zone)
    val pattern = if (is24Hour) "MMM d · HH:mm:ss z" else "MMM d · h:mm:ss a z"
    return DateTimeFormatter.ofPattern(pattern, Locale.getDefault()).format(zdt)
}

internal fun formatCadence(
    spec: JobSpec,
    compact: Boolean = false,
    is24Hour: Boolean = false,
): String {
    if (spec.phased) return if (compact) spec.label else spec.cadenceSummary
    if (spec.trigger is Trigger.Notification) {
        return if (compact) "On notification" else "On ${spec.label} notification"
    }
    return when (val t = spec.time) {
        is Schedule.Once -> "Once"
        is Schedule.Interval -> when {
            t.period == 3_600_000L -> if (compact) "Hourly" else "Every hour"
            t.period % 3_600_000L == 0L -> {
                val h = t.period / 3_600_000L
                if (compact) "Every ${h}h" else "Every $h hours"
            }
            t.period % 60_000L == 0L -> "Every ${t.period / 60_000L} min"
            else -> "Every ${t.period / 1000L} sec"
        }
        is Schedule.Wall -> {
            val clock = formatLocalClock(t.time, is24Hour)
            val daysLabel = when {
                t.on.size == 7 -> "Daily"
                t.on.size == 5 && t.on.none { it == java.time.DayOfWeek.SATURDAY || it == java.time.DayOfWeek.SUNDAY } -> "Weekdays"
                else -> t.on.sorted().joinToString(", ") {
                    it.getDisplayName(java.time.format.TextStyle.SHORT, Locale.getDefault())
                }
            }
            if (compact) daysLabel else "$daysLabel · $clock"
        }
        null -> spec.label
    }
}

internal fun pluralize(count: Int, singular: String, plural: String = "${singular}s"): String =
    if (count == 1) "1 $singular" else "$count $plural"

/** "12 min ago". Past a week, the date says more than a count of days. */
internal fun formatAgo(
    at: Long, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault(), is24Hour: Boolean = false,
): String {
    val minutes = (now - at) / 60_000L
    return when {
        minutes < 1 -> "Just now"
        minutes < 60 -> "$minutes min ago"
        minutes < 24 * 60 -> "${minutes / 60} h ago"
        minutes < 7 * 24 * 60 -> "${pluralize((minutes / (24 * 60)).toInt(), "day")} ago"
        else -> formatHumanTime(at, now, zone, is24Hour).substringBefore(" · ")
    }
}

internal fun nextRunIn(at: Long, now: Long = System.currentTimeMillis()): String {
    val minutes = (at - now + 59_999) / 60_000L
    return when {
        minutes < 1 -> "Next run due now"
        minutes < 60 -> "Next run in $minutes min"
        minutes < 24 * 60 -> "Next run in ${minutes / 60} h" + if (minutes % 60 > 0) " ${minutes % 60} min" else ""
        else -> "Next run in ${pluralize((minutes / (24 * 60)).toInt(), "day")}"
    }
}
