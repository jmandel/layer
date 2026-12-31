package dev.mandel.layer.scroll.ui

import android.net.Uri
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Format {
    private val monthDay = SimpleDateFormat("MMM d", Locale.US)

    fun relativeTime(timeMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        if (timeMs <= 0L) return ""
        val diffSec = ((nowMs - timeMs) / 1000L).coerceAtLeast(0L)
        return when {
            diffSec < 45 -> "now"
            diffSec < 3600 -> "${diffSec / 60}m"
            diffSec < 86_400 -> "${diffSec / 3600}h"
            diffSec < 7 * 86_400 -> "${diffSec / 86_400}d"
            else -> synchronized(monthDay) { monthDay.format(Date(timeMs)) }
        }
    }

    fun compactCount(n: Int): String = when {
        n <= 0 -> ""
        n < 1_000 -> n.toString()
        n < 10_000 -> String.format(Locale.US, "%.1fK", n / 1_000.0).removeSuffix(".0K").let {
            if (it.endsWith("K")) it else "${it}K"
        }
        n < 1_000_000 -> "${n / 1_000}K"
        else -> String.format(Locale.US, "%.1fM", n / 1_000_000.0).removeSuffix(".0M").let {
            if (it.endsWith("M")) it else "${it}M"
        }
    }

    fun hostOf(url: String): String = runCatching {
        Uri.parse(url).host?.removePrefix("www.").orEmpty()
    }.getOrDefault("")

    fun initials(name: String, handle: String): String {
        val src = name.trim().ifBlank { handle.trim().removePrefix("@") }
        val parts = src.split(Regex("\\s+")).filter { it.isNotBlank() }
        return when {
            parts.size >= 2 -> "${parts[0].first()}${parts[1].first()}".uppercase(Locale.US)
            src.length >= 2 -> src.take(2).uppercase(Locale.US)
            src.length == 1 -> src.uppercase(Locale.US)
            else -> "?"
        }
    }
}
