package dev.mandel.layer.pods.ui

import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.NowPick
import dev.mandel.layer.pods.model.NowPickReason
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The words on screen, as pure functions of the model (no Android, unit-tested
 * on the JVM). Everything is compact: rows have one line for the subtitle.
 */
object Fmt {
    private const val MIN = 60_000L
    private const val HOUR = 60 * MIN
    private const val DAY = 24 * HOUR

    /** "now", "12 min", "5 h", "3 d", "Nov 2", "Mar 2024". */
    fun ago(t: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        if (t <= 0) return ""
        val d = (now - t).coerceAtLeast(0)
        return when {
            d < MIN -> "now"
            d < HOUR -> "${d / MIN} min"
            d < DAY -> "${d / HOUR} h"
            d < 7 * DAY -> "${d / DAY} d"
            else -> date(t, now, zone)
        }
    }

    /** "Dec 17" this year (or within the last 6 months), "Mar 2024" otherwise. */
    fun date(t: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val a = Instant.ofEpochMilli(t).atZone(zone)
        val b = Instant.ofEpochMilli(now).atZone(zone)
        val recent = a.year == b.year || now - t < 180 * DAY
        return a.format(DateTimeFormatter.ofPattern(if (recent) "MMM d" else "MMM yyyy", Locale.getDefault()))
    }

    /** Clock-style: "4:05", "42:10", "1:02:03". */
    fun clock(ms: Long): String {
        val s = (ms.coerceAtLeast(0) / 1000)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    /** Spoken-style: "42 min", "1 h 5 min", "1 h". Under a minute is "<1 min". */
    fun words(ms: Long): String {
        if (ms <= 0) return ""
        val totalMin = (ms + 30_000) / MIN
        if (totalMin < 1) return "<1 min"
        val h = totalMin / 60
        val m = totalMin % 60
        return when {
            h == 0L -> "$m min"
            m == 0L -> "$h h"
            else -> "$h h $m min"
        }
    }

    fun left(ep: Episode): String {
        val d = ep.effectiveDurationMs
        return if (d > 0) words(d - ep.positionMs) + " left" else ""
    }

    fun percent(f: Float): String = "${(f * 100).roundToInt().coerceIn(0, 100)}%"

    /** Listening progress for a subtitle: "40%", or "Started" before the first percent. */
    fun progress(f: Float): String = if (f < 0.01f) "Started" else percent(f)

    /** "1,240". */
    fun count(n: Int): String = NumberFormat.getIntegerInstance(Locale.getDefault()).format(n)

    /** "820 KB", "48 MB", "1.2 GB". */
    fun bytes(n: Long): String {
        if (n <= 0) return "unknown size"
        val kb = n / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 10 -> "${gb.roundToInt()} GB"
            gb >= 1 -> "%.1f GB".format(gb)
            mb >= 1 -> "${mb.roundToInt()} MB"
            else -> "${kb.roundToInt().coerceAtLeast(1)} KB"
        }
    }

    /**
     * A show's activity line, whichever happened last:
     * listening ("40% · Ep 312") or a release ("New · Ep 313 · 2 h").
     * "New" only while the release is newer than the last listen and under a week old.
     */
    fun showSubtitle(f: Feed, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val listening = f.inProgressEpisodeTitle != null && f.inProgressFraction != null
        if (listening && f.lastListenAt >= f.newestReleaseAt) {
            return progress(f.inProgressFraction!!) + " · " + f.inProgressEpisodeTitle
        }
        val ep = f.latestEpisodeTitle
        val at = if (f.latestEpisodePublishedAt > 0) f.latestEpisodePublishedAt else f.newestReleaseAt
        if (ep != null) {
            val fresh = at > f.lastListenAt && now - at < 7 * DAY && f.unplayedCount > 0
            val prefix = if (fresh) "New · " else ""
            val time = ago(at, now, zone)
            return prefix + ep + if (time.isNotEmpty()) " · $time" else ""
        }
        if (listening) return progress(f.inProgressFraction!!) + " · " + f.inProgressEpisodeTitle
        return f.author.ifBlank { if (f.episodeCount > 0) "${count(f.episodeCount)} episodes" else "" }
    }

    /** Show page header: "Weekdays ~6am · 1,240 eps" (any count already in the cadence text is dropped, not repeated). */
    fun cadenceLine(f: Feed): String = listOfNotNull(
        cadence(f).takeIf { it.isNotBlank() },
        if (f.episodeCount > 0) "${count(f.episodeCount)} eps" else null,
    ).joinToString(" · ")

    /** "Weekly Thu ~6am", without any episode count. */
    fun cadence(f: Feed): String = f.cadenceSummary.replace(EPS_SUFFIX, "").trim()

    private val EPS_SUFFIX = Regex("""\s*·\s*[\d,.\u00a0]+\s*(eps|episodes)\s*$""")

    /** Episode row second line: "Dec 17 · 42 min" / "40% · 25 min left" / "Played · Dec 2", plus download state. */
    fun episodeMeta(ep: Episode, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val parts = mutableListOf<String>()
        when {
            ep.downloadState == DownloadState.DOWNLOADING -> parts += "Downloading ${percent(ep.downloadProgress)}"
            ep.downloadState == DownloadState.QUEUED -> parts += "Waiting to download"
            ep.downloadState == DownloadState.FAILED -> parts += "Download failed"
        }
        when {
            ep.isInProgress -> {
                parts += progress(ep.progressFraction)
                left(ep).takeIf { it.isNotEmpty() }?.let { parts += it }
            }
            else -> {
                if (ep.publishedAt > 0) parts += ago(ep.publishedAt, now, zone)
                words(ep.effectiveDurationMs).takeIf { it.isNotEmpty() }?.let { parts += it }
                if (ep.played) parts += "Played"
            }
        }
        if (ep.adCutCount > 0) parts += adsShort(ep.adCutCount)
        return parts.joinToString(" · ")
    }

    fun adsShort(n: Int) = if (n == 1) "1 ad removed" else "$n ads removed"

    /** Player: "2 ads removed · 3:40". Empty when nothing was cut. */
    fun adSummary(count: Int, totalMs: Long): String =
        if (count <= 0) "" else adsShort(count) + if (totalMs > 0) " · " + clock(totalMs) else ""

    /** Why a "now" row is there, in a few words: "Resume · 12 min left", "New · 2 h", "Up next". */
    fun nowReason(p: NowPick, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val ep = p.episode
        val show = p.feed.title.ifBlank { ep.showTitle }
        val why = when {
            ep.isInProgress -> left(ep).ifEmpty { percent(ep.progressFraction) }
            p.reason == NowPickReason.QUEUE_HEAD -> "Up next"
            ep.publishedAt > 0 && now - ep.publishedAt < 2 * DAY -> "New · " + ago(ep.publishedAt, now, zone)
            else -> words(ep.effectiveDurationMs)
        }
        return listOf(show, why).filter { it.isNotBlank() }.joinToString(" · ")
    }

    /** Speed chip: "1×", "1.2×". */
    fun speed(s: Float): String {
        val r = (s * 100).roundToInt() / 100f
        return (if (r == r.toInt().toFloat()) r.toInt().toString() else r.toString().trimEnd('0')) + "×"
    }
}
