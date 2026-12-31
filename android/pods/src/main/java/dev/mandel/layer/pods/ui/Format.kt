package dev.mandel.layer.pods.ui

import dev.mandel.layer.pods.model.AutoDeletePolicy
import dev.mandel.layer.pods.model.Chapter
import dev.mandel.layer.pods.model.DeleteDownloadsResult
import dev.mandel.layer.pods.model.DownloadOrigin
import dev.mandel.layer.pods.model.DownloadQueueItem
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.DownloadWaitReason
import dev.mandel.layer.pods.model.DownloadsActivityState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.EpisodeDisplayPrefs
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedSortMode
import dev.mandel.layer.pods.model.HomeState
import dev.mandel.layer.pods.model.LayerSyncMode
import dev.mandel.layer.pods.model.LayerSyncState
import dev.mandel.layer.pods.model.LibraryExportFormat
import dev.mandel.layer.pods.model.LibraryExportResult
import dev.mandel.layer.pods.model.LibraryExportStats
import dev.mandel.layer.pods.model.LibraryImportResult
import dev.mandel.layer.pods.model.PlaybackStateUi
import dev.mandel.layer.pods.model.PodcastSearchResult
import dev.mandel.layer.pods.model.PredictedEpisode
import dev.mandel.layer.pods.model.PredictiveCacheStatus
import dev.mandel.layer.pods.model.RefreshErrorClassifier
import dev.mandel.layer.pods.model.RefreshErrorKind
import dev.mandel.layer.pods.model.ShowDefaults
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/** The show page body: the episode list, or why there isn't one. */
enum class ShowBody { LIST, LOADING, ERROR, EMPTY }

/** The show notes section on EpisodePage: rendered notes, local/feed loading, or genuinely empty. */
enum class ShowNotesBody { CONTENT, LOADING_LOCAL, LOADING_FEED, EMPTY }

/** Recent row second line: [lead] is tinted (what's left to hear); [rest] is quiet. */
data class RecentLine(val lead: String, val rest: String) {
    val text: String get() = listOf(lead, rest).filter { it.isNotBlank() }.joinToString(" · ")
}

/** The home status line: [busy] lines are transient active progress; non-busy is whole-app offline only. */
data class HomeStatus(val text: String, val busy: Boolean = false)

/**
 * Show page error model: plain-English [message] plus whether "Pause updates" should be offered.
 * Transient connectivity errors (offline, DNS, timeout, dropped socket) offer only "Retry".
 */
data class ShowErrorUi(
    val message: String,
    val canPause: Boolean,
) {
    val bannerText: String get() = "Couldn't refresh · $message"
}

/** Quiet Layer sync status row in App Settings: [action] is non-null ONLY when user action is needed. */
data class LayerSyncStatusUi(
    val title: String,
    val detail: String,
    val action: String? = null,
    val isError: Boolean = false,
)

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

    /** [words] for tight badges, with the same rounding: "34m", "1h 5m", "2h", "<1m"; "" for nothing. */
    fun compactWords(ms: Long): String {
        if (ms <= 0) return ""
        val totalMin = (ms + 30_000) / MIN
        if (totalMin < 1) return "<1m"
        val h = totalMin / 60
        val m = totalMin % 60
        return when {
            h == 0L -> "${m}m"
            m == 0L -> "${h}h"
            else -> "${h}h ${m}m"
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

    /** Show page header: "Weekdays ~6am · 1,240 eps" (or "Updates paused · 1,240 eps" when [autoRefresh] is false). */
    fun cadenceLine(f: Feed, autoRefresh: Boolean = true): String = listOfNotNull(
        if (autoRefresh) cadence(f).takeIf { it.isNotBlank() } else "Updates paused",
        if (f.episodeCount > 0) "${count(f.episodeCount)} eps" else null,
    ).joinToString(" · ")

    /** "Weekly Thu ~6am", without any episode count. */
    fun cadence(f: Feed): String = f.cadenceSummary.replace(EPS_SUFFIX, "").trim()

    private val EPS_SUFFIX = Regex("""\s*·\s*[\d,.\u00a0]+\s*(eps|episodes)\s*$""")

    /**
     * Episode row second line: "Dec 17 · 42 min" / "40% · 25 min left", plus download state.
     * Played is never spelled out here: the row's filled check and dimming say it (One Indicator Per Fact).
     * [display] (global Episode display prefs) adds "S2 E14" and "48 MB", and can drop the date, duration
     * or ads count; progress and download state always show, since they say what a tap will do.
     */
    fun episodeMeta(ep: Episode, now: Long, zone: ZoneId = ZoneId.systemDefault(), display: EpisodeDisplayPrefs = EpisodeDisplayPrefs()): String {
        val parts = mutableListOf<String>()
        if (display.showEpisodeNumber) episodeNumber(ep.season, ep.episodeNumber).takeIf { it.isNotEmpty() }?.let { parts += it }
        when {
            ep.downloadState == DownloadState.DOWNLOADING -> parts += "Downloading ${percent(ep.downloadProgress)}"
            ep.downloadState == DownloadState.QUEUED -> parts += "Queued"
            ep.downloadState == DownloadState.FAILED -> parts += "Download failed"
        }
        when {
            ep.isInProgress -> {
                parts += progress(ep.progressFraction)
                if (display.showDuration) left(ep).takeIf { it.isNotEmpty() }?.let { parts += it }
            }
            else -> {
                if (display.showDate && ep.publishedAt > 0) parts += ago(ep.publishedAt, now, zone)
                if (display.showDuration) words(ep.effectiveDurationMs).takeIf { it.isNotEmpty() }?.let { parts += it }
            }
        }
        if (display.showFileSize && ep.fileSizeBytes > 0) parts += bytes(ep.fileSizeBytes)
        if (display.showAdCutCount && ep.adCutCount > 0) parts += adsShort(ep.adCutCount)
        return parts.joinToString(" · ")
    }

    /** "S2 E14", "E14", "S3" (season only), or "" when the feed numbers nothing. */
    fun episodeNumber(season: Int?, number: Int?): String {
        val s = season?.takeIf { it > 0 }
        val n = number?.takeIf { it > 0 }
        return listOfNotNull(s?.let { "S$it" }, n?.let { "E$it" }).joinToString(" ")
    }

    private val SEARCH_DATE_FMT = DateTimeFormatter.ofPattern("MMMM MMM d yyyy yyyy-MM-dd", Locale.US)

    /**
     * Real-time in-feed episode filter matching every whitespace-separated token against:
     * title, description/summary, season/episode number (`S2`, `E14`, `S2E14`, `season 2`, `#14`),
     * and published date (`Dec 17, 2026`, `December`, `2026-12-17`, relative date).
     */
    fun filterShowEpisodes(
        episodes: List<Episode>,
        query: String,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<Episode> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return episodes
        val tokens = trimmed.lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return episodes
        return episodes.filter { ep -> episodeMatchesTokens(ep, tokens, now, zone) }
    }

    internal fun episodeMatchesTokens(
        ep: Episode,
        tokens: List<String>,
        now: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean {
        val titleLower = ep.title.lowercase(Locale.ROOT)
        val summaryLower = ep.summary.lowercase(Locale.ROOT)
        var seHay: String? = null
        var dateHay: String? = null

        for (tok in tokens) {
            if (titleLower.contains(tok) || summaryLower.contains(tok)) continue

            if (seHay == null) {
                seHay = buildSeasonEpisodeSearchText(ep.season, ep.episodeNumber)
            }
            if (seHay.isNotEmpty() && seHay.contains(tok)) continue

            if (dateHay == null) {
                dateHay = if (ep.publishedAt > 0L) {
                    val dt = Instant.ofEpochMilli(ep.publishedAt).atZone(zone)
                    buildString {
                        append(dt.format(SEARCH_DATE_FMT))
                        append(' ')
                        append(fullDate(ep.publishedAt, zone))
                        append(' ')
                        append(ago(ep.publishedAt, now, zone))
                    }.lowercase(Locale.ROOT)
                } else {
                    ""
                }
            }
            if (dateHay.isNotEmpty() && dateHay.contains(tok)) continue

            return false
        }
        return true
    }

    private fun buildSeasonEpisodeSearchText(season: Int?, number: Int?): String {
        val s = season?.takeIf { it > 0 }
        val n = number?.takeIf { it > 0 }
        if (s == null && n == null) return ""
        return buildString {
            if (s != null) {
                append("s").append(s)
                append(" s").append("%02d".format(Locale.US, s))
                append(" season ").append(s).append(" season").append(s)
            }
            if (n != null) {
                if (isNotEmpty()) append(' ')
                append("e").append(n)
                append(" e").append("%02d".format(Locale.US, n))
                append(" ep").append(n).append(" ep ").append(n)
                append(" episode ").append(n).append(" #").append(n)
            }
            if (s != null && n != null) {
                append(" s").append(s).append("e").append(n)
                append(" s").append("%02d".format(Locale.US, s)).append("e").append("%02d".format(Locale.US, n))
            }
        }
    }

    /** Episode display sheet: "Off", "1 line", "2 lines", "3 lines". */
    fun descriptionLines(n: Int): String = when {
        n <= 0 -> "Off"
        n == 1 -> "1 line"
        else -> "$n lines"
    }

    fun adsShort(n: Int) = if (n == 1) "1 ad removed" else "$n ads removed"

    /** Full date for the episode page: "Dec 17, 2026" (always with the year: it's the record, not a glance). */
    fun fullDate(t: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        if (t <= 0) "" else Instant.ofEpochMilli(t).atZone(zone).format(DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.getDefault()))

    /**
     * Episode page metadata, one fact per entry: date, length (or what's left),
     * "S2 E14", size, ads removed. Every fact shows here regardless of the row
     * display prefs: this page is where you look things up.
     */
    fun episodeDetailMeta(ep: Episode, zone: ZoneId = ZoneId.systemDefault()): List<String> = buildList {
        fullDate(ep.publishedAt, zone).takeIf { it.isNotEmpty() }?.let { add(it) }
        val d = ep.effectiveDurationMs
        when {
            ep.isInProgress && d > 0 -> add("${words(d - ep.positionMs)} left of ${words(d)}")
            d > 0 -> add(words(d))
        }
        if (ep.played) add("Played")
        episodeNumber(ep.season, ep.episodeNumber).takeIf { it.isNotEmpty() }?.let { add(it) }
        if (ep.fileSizeBytes > 0) add(bytes(ep.fileSizeBytes))
        if (ep.adCutCount > 0) add(adSummary(ep.adCutCount, ep.adCutTotalMs))
    }

    /** The big button on the episode page: what a tap does right now. */
    fun playLabel(ep: Episode, current: Boolean, playing: Boolean): String = when {
        ep.played && !current -> "Replay"
        current && playing -> "Pause"
        current || ep.isInProgress -> "Resume"
        else -> "Play"
    }

    /**
     * A row's finished look (filled check, dimmed): played, with no play in flight for this episode.
     * A finished episode stays loaded in the mini-player, so [current] alone never hides it; [playing] and
     * [loading] may be the player's global state, so they only count while [current].
     */
    fun playedIdle(played: Boolean, current: Boolean, playing: Boolean, loading: Boolean): Boolean =
        played && !(current && (playing || loading))

    /** The loaded episode ran to its very end and nothing is in flight: the next tap starts it over. */
    fun ended(p: PlaybackStateUi): Boolean =
        p.episode != null && !p.isPlaying && !loading(p) && p.durationMs > 0L && p.positionMs >= p.durationMs

    /** The played toggle's action in the long-press sheet and the multi-select bar. */
    fun markPlayedLabel(played: Boolean): String = if (played) "Mark unplayed" else "Mark played"

    /** Loading means a tap or seek is in flight: the player deck's hairline sweeps and its subtitle says why. */
    fun loading(p: PlaybackStateUi): Boolean = p.isLoading || (p.isBuffering && (p.isPlaying || !p.statusText.isNullOrBlank()))

    /**
     * Mini-player second line: live status while loading ("Connecting…",
     * "Scanning for ads…"), then "Show · 23 min left".
     */
    fun miniSubtitle(p: PlaybackStateUi, positionMs: Long, durationMs: Long): String {
        val ep = p.episode ?: return ""
        val show = p.feed?.title?.takeIf { it.isNotBlank() } ?: ep.showTitle
        return when {
            loading(p) -> p.statusText?.takeIf { it.isNotBlank() } ?: if (p.isLoading) "Connecting…" else "Buffering…"
            p.recentAdSkipActive -> "Skipped ad"
            durationMs > 0 -> listOf(show, words(durationMs - positionMs) + " left").filter { it.isNotBlank() }.joinToString(" · ")
            else -> show
        }
    }

    // ---- player deck ----

    /** Right edge of the player deck: "34m left", "1h 5m left"; "" when the length is unknown or it's over. */
    fun deckRemaining(positionMs: Long, durationMs: Long): String =
        if (durationMs <= 0) "" else compactWords(durationMs - positionMs).let { if (it.isEmpty()) "" else "$it left" }

    /** Sleep pill: "24m", "<1m", "1h 5m"; "" when no timer is running. */
    fun sleepCountdown(remainingMs: Long?): String = compactWords(remainingMs ?: 0L)

    /**
     * The chapter title at a live position: [PlaybackStateUi.currentChapterTitle] for any position,
     * without allocating, so a derivedStateOf can ask on every frame.
     */
    fun chapterTitleAt(chapters: List<Chapter>, positionMs: Long): String? {
        var at: Chapter? = null
        for (c in chapters) if (c.startMs <= positionMs && (at == null || c.startMs > at.startMs)) at = c
        if (at == null || (at.endMs > at.startMs && positionMs >= at.endMs)) return null
        return at.title.trim().ifEmpty { null }
    }

    /**
     * Player deck second line, most useful fact first: live status while loading ("Connecting…"),
     * "Skipped ad" for the ~15 s it can still be played, the chapter that's playing, then the
     * show and (quietly) how many ads were cut.
     * Time left has its own slot ([deckRemaining]).
     */
    fun deckSubtitle(p: PlaybackStateUi, activeChapterTitle: String? = p.currentChapterTitle): String {
        if (p.episode == null && p.feed == null) return ""
        if (loading(p)) return p.statusText?.takeIf { it.isNotBlank() } ?: if (p.isLoading) "Connecting…" else "Buffering…"
        val ep = p.episode ?: return ""
        if (p.recentAdSkipActive) return "Skipped ad"
        if (!activeChapterTitle.isNullOrBlank()) return activeChapterTitle.trim()
        val show = p.feed?.title?.takeIf { it.isNotBlank() } ?: ep.showTitle
        return listOf(show, if (p.adCutCount > 0) adsShort(p.adCutCount) else "").filter { it.isNotBlank() }.joinToString(" · ")
    }

    // ---- Up Next ----

    /** The collapsed queue row without its trailing count, so a long title ellipsizes and the count still shows. */
    fun upNextLead(nextTitle: String): String = listOf("Up next", nextTitle.trim()).filter { it.isNotEmpty() }.joinToString(" · ")

    /** The collapsed queue row: "Up next · The Interview · 3"; "" when nothing is queued. */
    fun upNextSummary(nextTitle: String, count: Int): String = if (count <= 0) "" else "${upNextLead(nextTitle)} · ${count(count)}"

    /** A queued episode's second line: its show, then what's left to hear ("Hard Fork · 23 min left"). */
    fun queuedSubtitle(ep: Episode, show: String): String =
        listOf(show.ifBlank { ep.showTitle }, if (ep.isInProgress) left(ep) else words(ep.effectiveDurationMs))
            .filter { it.isNotBlank() }.joinToString(" · ")

    // ---- download strip & sheet ----

    /** Which download of the batch is running, counting the finished ones: the 3 in "3 of 18". */
    private fun batchPosition(s: DownloadsActivityState): Int = (s.completedInBatch + 1).coerceAtMost(s.batchTotal)

    /**
     * The strip without its trailing percent ("Downloading 3 of 18 · Reading Rainbow"), so the
     * strip can ellipsize a long show name and still show [downloadStripPercent].
     */
    fun downloadStripLead(s: DownloadsActivityState): String {
        val current = s.active.firstOrNull()
        return when {
            current != null -> listOf(
                "Downloading ${count(batchPosition(s))} of ${count(s.batchTotal)}",
                current.feedTitle.ifBlank { current.episodeTitle }.trim(),
            ).filter { it.isNotEmpty() }.joinToString(" · ")
            s.queued.isNotEmpty() -> waitLabel(s) + " · " + downloads(s.queued.size)
            s.failed.isNotEmpty() -> downloads(s.failed.size) + " failed · Review"
            else -> ""
        }
    }

    /** "42%" of the episode the strip names (the hairline above it is the whole batch); "" before the first byte. */
    fun downloadStripPercent(s: DownloadsActivityState): String =
        s.active.firstOrNull()?.progress?.takeIf { it > 0f }?.let { percent(it) }.orEmpty()

    /** "Downloading 3 of 18 · Reading Rainbow · 42%", "Waiting for Wi-Fi · 4 downloads", "2 downloads failed · Review", "" when idle. */
    fun downloadStripText(s: DownloadsActivityState): String =
        listOf(downloadStripLead(s), downloadStripPercent(s)).filter { it.isNotEmpty() }.joinToString(" · ")

    /** Why queued downloads aren't moving: "Waiting for connection", "Waiting for Wi-Fi", or just "Queued". */
    fun waitLabel(s: DownloadsActivityState): String = when (s.waitReason) {
        DownloadWaitReason.OFFLINE -> "Waiting for connection"
        DownloadWaitReason.NEEDS_WIFI -> "Waiting for Wi-Fi"
        DownloadWaitReason.NONE -> "Queued"
    }

    /** A queued episode's own label: "Waiting" while nothing is downloading at all, "Queued" behind another download. */
    fun queuedLabel(s: DownloadsActivityState): String = if (s.activeCount == 0) "Waiting" else "Queued"

    /** Snackbar after asking for downloads: one episode ([count] null), or a batch. */
    fun downloadStarted(online: Boolean, count: Int? = null): String = when {
        !online -> "Will download when you're online"
        count == null -> "Downloading…"
        count == 1 -> "Downloading 1 episode"
        else -> "Downloading ${count(count)} episodes"
    }

    private fun downloads(n: Int): String = if (n == 1) "1 download" else "${count(n)} downloads"

    /** Under the Downloads title: "3 of 18 · 240 MB left", "4 queued" before any has started, "2 failed" when that's all that's left. */
    fun downloadsSheetHeader(s: DownloadsActivityState): String = when {
        s.activeAndQueuedCount > 0 -> listOfNotNull(
            if (s.active.isNotEmpty()) "${count(batchPosition(s))} of ${count(s.batchTotal)}" else "${count(s.queued.size)} queued",
            s.remainingBytesEstimate.takeIf { it > 0 }?.let { bytes(it) + " left" },
        ).joinToString(" · ")
        s.failed.isNotEmpty() -> "${count(s.failed.size)} failed"
        else -> ""
    }

    /** One active download: "42% · 14 / 33 MB", "42%" when the size is unknown, "Starting…" before the first byte. */
    fun downloadItemProgress(item: DownloadQueueItem): String {
        if (item.progress <= 0f && item.bytesDownloaded <= 0L) return "Starting…"
        if (item.totalBytes <= 0L) return if (item.progress > 0f) percent(item.progress) else bytes(item.bytesDownloaded)
        val done = if (item.bytesDownloaded > 0L) item.bytesDownloaded.coerceAtMost(item.totalBytes)
        else (item.totalBytes * item.progress.coerceIn(0f, 1f).toDouble()).toLong()
        val fraction = if (item.progress > 0f) item.progress else (done.toDouble() / item.totalBytes).toFloat()
        return percent(fraction) + " · " + bytesOf(done, item.totalBytes)
    }

    /** "14 / 33 MB", "0.4 / 1.2 GB": one shared unit, chosen by the total. */
    private fun bytesOf(done: Long, total: Long): String {
        if (total >= GIB) return "%.1f / %.1f GB".format(Locale.US, done.toDouble() / GIB, total.toDouble() / GIB)
        val (unit, name) = if (total >= MIB) MIB to "MB" else 1024L to "KB"
        return "${(done.toDouble() / unit).roundToInt()} / ${(total.toDouble() / unit).roundToInt()} $name"
    }

    /** Who asked for this download: you, show auto-download, or Smart Cache. */
    fun downloadOriginTag(origin: DownloadOrigin): String = when (origin) {
        DownloadOrigin.AUTO_CACHE -> "Smart cache"
        DownloadOrigin.AUTO -> "Auto"
        else -> "Manual"
    }

    /** A bare web address in plain-text notes, as [start, end) plus the URL to open. */
    data class Link(val start: Int, val end: Int, val url: String)

    /**
     * Web addresses in plain text (show notes from feeds that ship no HTML).
     * Trailing sentence punctuation and an unbalanced closing bracket stay text.
     */
    fun links(text: String): List<Link> = URL.findAll(text).mapNotNull { m ->
        var end = m.range.last + 1
        while (end > m.range.first && text[end - 1] in ".,;:!?'\"") end--
        if (end > m.range.first && text[end - 1] == ')' && text.substring(m.range.first, end).count { it == '(' } < text.substring(m.range.first, end).count { it == ')' }) end--
        val raw = text.substring(m.range.first, end)
        if (raw.length < 4 || '.' !in raw) return@mapNotNull null
        Link(m.range.first, end, if (raw.startsWith("http", ignoreCase = true)) raw else "https://$raw")
    }.toList()

    /** A timestamp in show notes ("12:34", "1:02:03") as [start, end) and where it points. */
    data class Stamp(val start: Int, val end: Int, val ms: Long)

    /**
     * Timestamps in notes ("(12:34) Interview", "1:02:03 – Outro"). Minutes
     * and seconds must be two digits after a colon, so ratios and times of
     * day like "3:1" don't match; anything glued to other digits or colons is skipped.
     */
    fun timestamps(text: String): List<Stamp> = STAMP.findAll(text).mapNotNull { m ->
        val parts = m.value.split(':').map { it.toLong() }
        val (h, mm, ss) = if (parts.size == 3) Triple(parts[0], parts[1], parts[2]) else Triple(0L, parts[0], parts[1])
        if (ss >= 60 || (parts.size == 3 && mm >= 60)) return@mapNotNull null
        Stamp(m.range.first, m.range.last + 1, ((h * 60 + mm) * 60 + ss) * 1000)
    }.toList()

    private val STAMP = Regex("""(?<![\d:.])(?:\d{1,2}:)?\d{1,2}:\d{2}(?![\d:])""")

    /**
     * Which characters of HTML-rendered notes to keep: no image placeholders
     * (U+FFFC), no run of more than one blank line, no leading or trailing
     * whitespace. Ranges (not a new string) so links and styles survive.
     */
    fun tidyRanges(text: String): List<IntRange> {
        val keep = BooleanArray(text.length) { text[it] != '\uFFFC' }
        // Collapse: within a whitespace run holding 3+ newlines, keep just the first two newlines.
        var i = 0
        while (i < text.length) {
            if (!text[i].isWhitespace() && text[i] != '\uFFFC') { i++; continue }
            var j = i
            while (j < text.length && (text[j].isWhitespace() || text[j] == '\uFFFC')) j++
            val newlines = (i until j).count { text[it] == '\n' }
            if (newlines >= 2) {
                var kept = 0
                for (k in i until j) keep[k] = text[k] == '\n' && kept++ < 2
            }
            i = j
        }
        // Trim both ends.
        var a = 0
        while (a < text.length && (!keep[a] || text[a].isWhitespace())) keep[a++] = false
        var b = text.length - 1
        while (b >= a && (!keep[b] || text[b].isWhitespace())) keep[b--] = false
        val out = mutableListOf<IntRange>()
        var start = -1
        for (k in text.indices) {
            if (keep[k] && start < 0) start = k
            if (!keep[k] && start >= 0) { out += start until k; start = -1 }
        }
        if (start >= 0) out += start until text.length
        return out
    }

    private val URL = Regex("""(?i)\b(?:https?://|www\.)[^\s<>"]+""")

    /** Player: "2 ads removed · 3:40". Empty when nothing was cut. */
    fun adSummary(count: Int, totalMs: Long): String =
        if (count <= 0) "" else adsShort(count) + if (totalMs > 0) " · " + clock(totalMs) else ""

    /** For You row second line: the predictor's reason, then the show ("Usually weekday mornings · Up First"). */
    fun predictionLine(p: PredictedEpisode): String {
        val show = p.feed.title.ifBlank { p.episode.showTitle }
        return listOf(p.reason.trim(), show).filter { it.isNotBlank() }.distinct().joinToString(" · ")
    }

    /** Recent row second line: primary-tinted time left for in-progress, quiet played-ago for finished. */
    fun recentLine(ep: Episode, show: String, playedAt: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): RecentLine =
        if (!ep.played) RecentLine(left(ep).ifBlank { "In progress" }, show)
        else RecentLine("", listOf(playedAgo(playedAt, now, zone), show).filter { it.isNotBlank() }.joinToString(" · "))

    /** "Played just now", "Played 12 min ago", "Played 2 h ago", "Played 3 d ago", "Played Dec 2", or "Played". */
    fun playedAgo(at: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        if (at <= 0L) return "Played"
        val rel = ago(at, now, zone)
        return when {
            rel.isEmpty() -> "Played"
            rel == "now" -> "Played just now"
            now - at < 7 * DAY -> "Played $rel ago"
            else -> "Played $rel"
        }
    }

    /**
     * Truthful Show Notes state: never asserts absence while hydrating from SQLite or refreshing a feed.
     * [parsed] is the rendered notes for the current [html]/[summary], or null while still parsing.
     */
    fun showNotesBody(
        html: String,
        summary: String,
        parsed: CharSequence?,
        loaded: Boolean,
        refreshing: Boolean,
        lastRefreshAt: Long,
        canAutoRefresh: Boolean,
        mediaUrl: String,
    ): ShowNotesBody = when {
        !parsed.isNullOrEmpty() -> ShowNotesBody.CONTENT
        parsed == null && (html.isNotBlank() || summary.isNotBlank()) -> ShowNotesBody.CONTENT
        !loaded -> ShowNotesBody.LOADING_LOCAL
        refreshing || (lastRefreshAt <= 0L && canAutoRefresh && mediaUrl.isBlank()) -> ShowNotesBody.LOADING_FEED
        else -> ShowNotesBody.EMPTY
    }

    private val HTML_TAG = Regex("<[a-zA-Z/!]")
    private val HTML_ENTITY = Regex("&(#\\d+|#[xX][0-9a-fA-F]+|[a-zA-Z]+);")
    private val NOTES_BLANK_RUN = Regex("[ \\n]*\\n[ \\n]*\\n[ \\n]*")

    fun hasMarkup(s: String): Boolean = HTML_TAG.containsMatchIn(s) || HTML_ENTITY.containsMatchIn(s)

    /** Text with HTML entities but no tags keeps its line breaks when read as HTML. */
    fun notesHtml(raw: String): String = if (HTML_TAG.containsMatchIn(raw)) raw else raw.replace("\n", "<br>")

    /** A cheap plain preview for Frame 0: one bounded pass, no HTML parser, no LRU cache gate. */
    fun notesPreview(raw: String, max: Int = 1_500): String {
        if (raw.isBlank()) return ""
        if (!hasMarkup(raw)) return raw.trim()
        val s = notesHtml(raw)
        val out = StringBuilder()
        var i = 0
        while (i < s.length && out.length < max) {
            val c = s[i]
            val next = s.getOrNull(i + 1)
            if (c == '<' && next != null && (next.isLetter() || next == '/' || next == '!')) {
                val end = s.indexOf('>', i)
                if (end < 0) break
                when (s.substring(i + 1, end).trimStart('/').takeWhile { it.isLetterOrDigit() }.lowercase(Locale.ROOT)) {
                    "p", "div", "ul", "ol", "blockquote", "h1", "h2", "h3", "h4", "h5", "h6" -> out.append("\n\n")
                    "br", "li", "tr" -> out.append('\n')
                }
                i = end + 1
                continue
            }
            if (c == '&') {
                val end = s.indexOf(';', i)
                val decoded = if (end in (i + 2)..(i + 9)) decodeEntity(s.substring(i + 1, end)) else null
                if (decoded != null) {
                    out.append(decoded)
                    i = end + 1
                    continue
                }
            }
            if (!c.isWhitespace()) out.append(c)
            else if (out.isNotEmpty() && !out.last().isWhitespace()) out.append(' ')
            i++
        }
        return out.toString().replace(NOTES_BLANK_RUN, "\n\n").trim()
    }

    private fun decodeEntity(name: String): String? = when (name) {
        "amp" -> "&"
        "lt" -> "<"
        "gt" -> ">"
        "quot" -> "\""
        "apos" -> "'"
        "nbsp" -> " "
        "lsquo" -> "‘"
        "rsquo" -> "’"
        "ldquo" -> "“"
        "rdquo" -> "”"
        "ndash" -> "–"
        "mdash" -> "—"
        "hellip" -> "…"
        else -> {
            val code = when {
                name.startsWith("#x", ignoreCase = true) -> name.drop(2).toIntOrNull(16)
                name.startsWith("#") -> name.drop(1).toIntOrNull()
                else -> null
            }
            code?.takeIf { it > 0 && Character.isValidCodePoint(it) }?.let { String(Character.toChars(it)) }
        }
    }

    /** Sort menu entries (the chip itself shows the short [FeedSortMode.label]). */
    fun sortName(m: FeedSortMode): String = when (m) {
        FeedSortMode.ALPHABETICAL -> "A–Z"
        FeedSortMode.RECENT_RELEASE -> "Newest release"
        FeedSortMode.RECENTLY_PLAYED -> "Recently played"
        FeedSortMode.UNPLAYED -> "Most unplayed"
    }

    /** Tiles grid: 3 columns on a phone or half an unfolded Fold (~336 dp), 5 at ~670 dp, at most 8 on big screens. */
    fun tileColumns(widthDp: Float): Int = (widthDp / 128f).toInt().coerceIn(3, 8)

    /** Space between tiles: half a Fold gives up 2 dp so its three stay close to cover-screen size (~97 dp). */
    fun tileGap(widthDp: Float): Float = if (Split.isHalfPane(widthDp)) 10f else 12f

    private const val GIB = 1024L * 1024L * 1024L
    private const val MIB = 1024L * 1024L

    /** Budget chips: "1 GB", "5 GB", "20 GB" (whole GB; "512 MB" below one). */
    fun budget(bytes: Long): String =
        if (bytes >= GIB) "${(bytes.toDouble() / GIB).roundToInt()} GB" else "${(bytes / MIB).coerceAtLeast(1)} MB"

    /** "1.8 / 5 GB"; small amounts in MB ("640 MB / 5 GB"); nothing yet is "0 / 5 GB". */
    fun cacheUsage(used: Long, budgetBytes: Long): String {
        val b = budget(budgetBytes)
        return when {
            used <= 0 -> "0 / $b"
            used < GIB / 10 -> "${(used / MIB).coerceAtLeast(1)} MB / $b"
            else -> "%.1f / %s".format(Locale.US, used.toDouble() / GIB, b)
        }
    }

    /** The storage total excludes pins and includes started episodes, so it cannot count picks. */
    fun cachePill(s: PredictiveCacheStatus, picks: Int): String {
        val label = if (picks == 1) "1 pick" else "${count(picks)} picks"
        return when {
            !s.enabled -> "$label · Smart Cache off"
            s.isRunning -> "$label · Caching…"
            else -> "$label · " + cacheUsage(s.usedBytes, s.budgetBytes)
        }
    }

    /** Under the storage bar: "14 episodes · 1.8 / 5 GB". */
    fun cacheCaption(s: PredictiveCacheStatus): String =
        (if (s.cachedCount == 1) "1 episode" else "${count(s.cachedCount)} episodes") + " · " + cacheUsage(s.usedBytes, s.budgetBytes)

    /** The quiet line that says pinned downloads are separate and safe. */
    fun manualCaption(s: PredictiveCacheStatus): String = when (s.manualCount) {
        0 -> "Episodes you download yourself are never touched"
        1 -> "Your 1 download" + (if (s.manualUsedBytes > 0) " (${bytes(s.manualUsedBytes)})" else "") + " is kept separately, never removed"
        else -> "Your ${count(s.manualCount)} downloads" + (if (s.manualUsedBytes > 0) " (${bytes(s.manualUsedBytes)})" else "") + " are kept separately, never removed"
    }

    /** "Optimizing · Up First", "Last optimized 2 h ago", "Last optimized just now", "Not optimized yet". */
    fun lastOptimized(s: PredictiveCacheStatus, now: Long, zone: ZoneId = ZoneId.systemDefault()): String = when {
        s.isRunning -> "Optimizing" + (s.currentTitle?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "…")
        s.lastError != null -> "Last run failed · " + s.lastError
        s.lastRunAt <= 0 -> "Not optimized yet · runs on Wi-Fi while charging"
        else -> ago(s.lastRunAt, now, zone).let { if (it == "now") "Last optimized just now" else if (now - s.lastRunAt < 7 * DAY) "Last optimized $it ago" else "Last optimized $it" }
    }

    /** Spoken offline state, for content descriptions. */
    fun offline(ep: Episode): String = when {
        ep.isAutoCached -> "Auto-cached, plays offline"
        ep.isPinnedDownload || ep.downloadState == DownloadState.DOWNLOADED -> "Downloaded, plays offline"
        else -> "Streams"
    }

    /** A feed's address as people say it: "feeds.npr.org" (no scheme, no "www."); "" if unparseable. */
    fun host(url: String): String {
        val h = runCatching { java.net.URI(url.trim()).host }.getOrNull()
            ?: url.trim().substringAfter("://", "").substringBefore('/').substringBefore('?')
        return h.lowercase().removePrefix("www.")
    }

    /**
     * What the show page body is:
     * - Any episodes present -> LIST
     * - Unhydrated `peekShow` shell (`!episodesLoaded`) -> LOADING (never flash EMPTY/ERROR!)
     * - Actively refreshing -> LOADING
     * - Error with 0 episodes -> ERROR
     * - Never fetched (`fetchedAt <= 0L`) -> LOADING
     * - Otherwise -> EMPTY
     */
    fun showBody(
        episodes: Int,
        refreshing: Boolean,
        fetchedAt: Long,
        error: String?,
        episodesLoaded: Boolean = true,
        autoRefresh: Boolean = true,
    ): ShowBody = when {
        episodes > 0 -> ShowBody.LIST
        !episodesLoaded -> ShowBody.LOADING
        refreshing -> ShowBody.LOADING
        !autoRefresh -> ShowBody.EMPTY
        error != null -> ShowBody.ERROR
        fetchedAt <= 0L -> ShowBody.LOADING
        else -> ShowBody.EMPTY
    }

    /**
     * Anti-flash rule for the centered show spinner: delay 120 ms whenever we are still hydrating
     * local SQLite (`!episodesLoaded`, ~3 ms on WAL) or refreshing a previously fetched show
     * (`fetchedAt > 0L`), so local opens paint the complete episode list on the next frame with
     * zero spinner flash while slow network fetches still show the spinner after 120 ms.
     */
    fun shouldDelayShowSpinner(body: ShowBody, episodesLoaded: Boolean, fetchedAt: Long): Boolean =
        body == ShowBody.LOADING && (!episodesLoaded || fetchedAt > 0L)

    private val EXCEPTION_CLASS_PREFIX = Regex("""^([a-z]+\.)+[A-Za-z]*(Exception|Error):\s*""")
    private val HTTP_STATUS_CODE = Regex("""(?i)\bHTTP\s+(\d{3})\b""")

    /**
     * One calm, plain-English line for a fetch or parser error (at most ~80 chars).
     * Translates raw `XmlPullParser`, `CLEARTEXT`, HTTP status, and socket errors — including
     * already-stored `last_error` strings in SQLite — without leading "Couldn't" / "Failed to"
     * so it reads cleanly both standalone and after "Couldn't refresh · <msg>".
     */
    fun fetchError(e: String): String {
        val raw = e.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        if (raw.isEmpty()) return "Unknown error"
        val cleaned = raw.replace(EXCEPTION_CLASS_PREFIX, "").trim()
        val low = raw.lowercase(Locale.ROOT)

        // 1. Explicit HTTP status codes first (404/403/5xx often carry HTML bodies)
        HTTP_STATUS_CODE.find(cleaned)?.let { m ->
            return when (val code = m.groupValues[1].toIntOrNull()) {
                404 -> "No feed found at this address (404)"
                410 -> "Feed is no longer available (410)"
                401, 403 -> "This feed is private or blocking access"
                429 -> "The server asked to wait before trying again"
                in 500..599 -> "The server is having problems ($code)"
                else -> cleaned.take(80)
            }
        }

        // 2. Android cleartext http:// policy
        if ("cleartext" in low) {
            return "This feed uses an insecure http:// address"
        }

        // 3. HTML web page returned instead of RSS (including stored XmlPullParser failures on HTML)
        val hasHtmlMarker = "<!doctype html" in low ||
            "<html" in low ||
            "<head" in low ||
            "<body" in low ||
            "<meta " in low ||
            "<script" in low ||
            "text/html" in low ||
            "crossorigin" in low ||
            "preconnect" in low ||
            "stylesheet" in low ||
            "attr.value missing" in low
        if (hasHtmlMarker) {
            return "This link opens a web page, not a podcast feed"
        }

        // 4. Other raw XML parser errors without HTML markers
        val hasXmlParserMarker = "xmlpullparser" in low ||
            "start_tag" in low ||
            "end_tag" in low ||
            "unexpected token" in low ||
            "unterminated entity" in low ||
            ("unterminated" in low && "xml" in low) ||
            ("expected:" in low && "position:" in low) ||
            "not well-formed" in low ||
            "content is not allowed in prolog" in low
        if (hasXmlParserMarker) {
            return "This podcast feed has an error and can't be read"
        }

        // 5. Network / TLS / connectivity errors
        if (
            "unknownhostexception" in low ||
            "unable to resolve host" in low ||
            "no address associated with hostname" in low ||
            "no route to host" in low ||
            "network is unreachable" in low ||
            "no internet" in low ||
            "device offline" in low
        ) {
            return "No connection, or the server is unavailable"
        }
        if ("sockettimeoutexception" in low || "timed out" in low || "timeout" in low) {
            return "The server took too long to respond"
        }
        if (
            "connectexception" in low ||
            "connection refused" in low ||
            "connection reset" in low ||
            "connection abort" in low ||
            "failed to connect" in low ||
            "unexpected end of stream" in low
        ) {
            return "The connection to the server failed"
        }
        if (
            "sslhandshakeexception" in low ||
            "sslexception" in low ||
            "certpathvalidatorexception" in low ||
            "certificateexception" in low ||
            "trust anchor" in low
        ) {
            return "A secure connection to the server failed"
        }
        if (cleaned.equals("Empty response", ignoreCase = true)) {
            return "The feed came back empty"
        }

        val msg = cleaned.ifBlank { "Unknown error" }
        return if (msg.length > 80) msg.take(79).trimEnd() + "…" else msg
    }

    /**
     * Pure ShowPage error model combining [fetchError] copy with [RefreshErrorClassifier]:
     * transient connectivity errors offer only "Retry" (`canPause = false`), while genuine
     * persistent feed/server errors (404/410, HTML/XML parse, cleartext, TLS, 5xx) also offer
     * "Pause updates" (`canPause = true`).
     */
    fun showError(raw: String?): ShowErrorUi? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return ShowErrorUi(
            message = fetchError(trimmed),
            canPause = RefreshErrorClassifier.classify(trimmed) == RefreshErrorKind.PERSISTENT_FEED_ERROR,
        )
    }

    /**
     * The line under the home hairline: ONLY transient active progress
     * ("Fetching feeds · 12 / 79 · Up First") or whole-app Layer sync offline
     * ("Layer sync offline · last synced 2 h ago").
     *
     * Never displays persistent individual-feed errors or dead/unfetched feed counts —
     * per-show issues live quietly inside that show's own page (UX Manifesto §6).
     */
    fun homeStatus(home: HomeState, now: Long, zone: ZoneId = ZoneId.systemDefault()): HomeStatus? {
        val r = home.refresh
        val s = home.sync
        return when {
            r.active -> HomeStatus(
                listOfNotNull(
                    "Fetching feeds",
                    if (r.total > 0) "${count(r.completed.coerceIn(0, r.total))} / ${count(r.total)}" else null,
                    r.currentTitle?.takeIf { it.isNotBlank() },
                ).joinToString(" · ") + if (r.total <= 0 && r.currentTitle.isNullOrBlank()) "…" else "",
                busy = true,
            )
            s.mode == LayerSyncMode.CONNECTED && s.stale -> HomeStatus(
                "Layer sync offline · last synced " + if (s.lastOkAt <= 0L) "never" else ago(s.lastOkAt, now, zone).let {
                    if (it == "now") "just now" else if (now - s.lastOkAt < 7 * DAY) "$it ago" else it
                },
            )
            else -> null
        }
    }

    /** Transient snackbar copy when a manual Home refresh fails on every single feed (whole-app offline). */
    fun homeRefreshFailedMessage(refresh: dev.mandel.layer.pods.model.RefreshProgress): String? =
        if (refresh.allFailed) "Couldn't refresh shows · Check your connection" else null

    /** Speed chip: "1×", "1.2×". */
    fun speed(s: Float): String {
        val r = (s * 100).roundToInt() / 100f
        return (if (r == r.toInt().toFloat()) r.toInt().toString() else r.toString().trimEnd('0')) + "×"
    }

    /** [speed] moved by [steps] of 0.05×, inside the allowed range. */
    fun stepSpeed(speed: Float, steps: Int): Float = ShowDefaults.clampSpeed(((speed * 100).roundToInt() + 5 * steps) / 100f)

    private val SPEED_INPUT = Regex("""\d?([.,]\d{0,2})?""")

    /** Whether [text] can be typed on the way to a speed: one digit, then up to two decimals. */
    fun isSpeedInput(text: String): Boolean = SPEED_INPUT.matches(text)

    /** A typed speed ("1.35", "1,35", ".8"), clamped to the allowed range; null when it isn't a number. */
    fun parseSpeed(text: String): Float? =
        text.trim().replace(',', '.').toFloatOrNull()?.takeIf { it.isFinite() }?.let(ShowDefaults::clampSpeed)

    /** Full player uses two side-by-side panes on unfolded Fold (~673 dp) or compact landscape. */
    fun playerTwoPane(widthDp: Float, heightDp: Float): Boolean =
        widthDp >= 580f || (widthDp >= 480f && heightDp < 540f)

    /** Cap full-player artwork by both width and available height so transport controls never clip off-screen. */
    fun playerArtSizeDp(widthDp: Float, heightDp: Float, twoPane: Boolean): Float = if (twoPane) {
        minOf(widthDp * 0.36f, (heightDp - 96f).coerceAtLeast(140f), 280f).coerceAtLeast(140f)
    } else {
        minOf(widthDp * 0.62f, (heightDp * 0.34f).coerceAtLeast(140f), 280f).coerceAtLeast(140f)
    }

    /** Feedback after deleting a download, accounting for the active-playback guard (M10). */
    fun deleteDownloadMessage(res: DeleteDownloadsResult, isAutoCached: Boolean): String = when {
        res.skippedPlayingCount > 0 -> res.message?.takeIf { it.isNotBlank() } ?: "Pause playback before deleting the playing episode"
        res.deletedCount > 0 -> if (isAutoCached) "Removed from cache" else "Download deleted"
        else -> res.message?.takeIf { it.isNotBlank() } ?: "Download removed"
    }

    /** Confirmation copy when switching a show's auto-delete policy to "Right away" while played downloads exist. */
    fun autoDeleteConfirmBody(playedDownloadCount: Int): String = if (playedDownloadCount == 1) {
        "This will immediately delete 1 played download for this show."
    } else {
        "This will immediately delete ${count(playedDownloadCount)} played downloads for this show."
    }

    // ---- defaults for all shows ----

    private fun shows(n: Int): String = if (n == 1) "1 show" else "${count(n)} shows"

    /**
     * How far a global default reaches: "78 shows follow · 1 custom", "79 shows follow", "1 show follows".
     * [detail] leads when given ("Stream · 79 shows follow") and stands alone while there are no shows.
     */
    fun defaultsReach(followCount: Int, customCount: Int, detail: String? = null): String {
        if (followCount <= 0 && customCount <= 0) return detail ?: ""
        return listOfNotNull(
            detail?.takeIf { it.isNotBlank() },
            shows(followCount) + if (followCount == 1) " follows" else " follow",
            if (customCount > 0) "${count(customCount)} custom" else null,
        ).joinToString(" · ")
    }

    /** "Delete after playing" choices, short enough for three segments. */
    fun autoDeleteShortLabel(policy: AutoDeletePolicy): String = when (policy) {
        AutoDeletePolicy.IMMEDIATE -> "Right away"
        AutoDeletePolicy.AFTER_24H -> "After 24 h"
        AutoDeletePolicy.NEVER -> "Never"
    }

    /** "Keep latest 3 episodes", "Keep latest episode". */
    fun keepLatest(n: Int): String = if (n == 1) "Keep latest episode" else "Keep latest ${count(n)} episodes"

    /** App Settings: every default in one line, "Check on · After 24 h · Stream · Ads cut · 1.2×". */
    fun showDefaultsSummaryLine(d: ShowDefaults): String = listOf(
        if (d.autoRefresh) "Check on" else "Paused",
        autoDeleteShortLabel(d.autoDeletePolicy),
        if (d.autoDownload) "Download ${count(d.autoDownloadKeep)}" else "Stream",
        if (d.removeAds) "Ads cut" else "Ads kept",
        speed(d.playbackSpeed),
    ).joinToString(" · ")

    /** Before pausing checks globally: "78 shows will stop checking for new episodes. 1 show with a custom setting keeps it." */
    fun stopCheckingConfirmBody(followCount: Int, customCount: Int): String =
        "${shows(followCount)} will stop checking for new episodes." + when {
            customCount <= 0 -> ""
            customCount == 1 -> " 1 show with a custom setting keeps it."
            else -> " ${shows(customCount)} with custom settings keep theirs."
        }

    /** Before downloading globally: "New episodes for 75 shows will download automatically (up to 3 per show)." */
    fun autoDownloadConfirmBody(followCount: Int, keep: Int): String =
        "New episodes for ${shows(followCount)} will download automatically (up to ${count(keep)} per show)."

    /** Before the global "Right away": "12 played downloads (1.2 GB) across shows using defaults." */
    fun globalImmediateDeleteConfirmBody(count: Int, totalBytes: Long): String =
        (if (count == 1) "1 played download" else "${Fmt.count(count)} played downloads") +
            (if (totalBytes > 0L) " (${bytes(totalBytes)})" else "") + " across shows using defaults."

    // ---- add show ----

    /** The line under the Add show field: "Checking feed…", "Searching…", "12 shows", or "" with nothing to say. */
    fun addShowStatus(checking: Boolean, searching: Boolean, found: Int): String = when {
        checking -> "Checking feed…"
        searching -> "Searching…"
        found > 0 -> shows(found)
        else -> ""
    }

    /** "Walter Isaacson · 74 episodes"; the genre stands in for a missing author, and an unknown count is left out. */
    fun searchResultSubtitle(s: PodcastSearchResult): String = listOf(
        s.author.ifBlank { s.genre }.trim(),
        if (s.episodeCount > 0) episodes(s.episodeCount) else "",
    ).filter { it.isNotEmpty() }.joinToString(" · ")

    /** For a show that's already here. */
    fun inLibrary(f: Feed): String = if (f.archived) "In your archived shows" else "Already in your library"

    // ---- export & import ----

    private fun episodes(n: Int): String = if (n == 1) "1 episode" else "${count(n)} episodes"

    /** The feeds list holds active shows only: "79 shows". */
    fun exportFeedsCount(s: LibraryExportStats): String = shows(s.activeFeedCount)

    /** A backup holds archived shows too: "79 shows · 412 episodes of history", "82 shows (3 archived)". */
    fun exportBackupCount(s: LibraryExportStats, includeHistory: Boolean): String = listOfNotNull(
        shows(s.totalFeedCount) + if (s.archivedFeedCount > 0) " (${count(s.archivedFeedCount)} archived)" else "",
        if (includeHistory) "${episodes(s.touchedEpisodeCount)} of history" else null,
    ).joinToString(" · ")

    /** "Exported 79 shows", "Backed up 79 shows · 412 episodes of history", "Backed up 79 shows and settings". */
    fun exportResultMessage(r: LibraryExportResult): String = when {
        r.format == LibraryExportFormat.OPML -> "Exported ${shows(r.feedCount)}"
        r.includePlaybackHistory && r.episodeCount > 0 -> "Backed up ${shows(r.feedCount)} · ${episodes(r.episodeCount)} of history"
        else -> "Backed up ${shows(r.feedCount)} and settings"
    }

    /** What the file changed: "Added 12 shows · Updated 40 episodes and settings", or that it changed nothing. */
    fun importResultMessage(r: LibraryImportResult): String {
        val updated = listOfNotNull(
            if (r.episodesUpdated > 0) episodes(r.episodesUpdated) else null,
            if (r.defaultsUpdated || r.feedPrefsUpdated > 0) "settings" else null,
        ).joinToString(" and ")
        return listOfNotNull(
            if (r.feedsAdded > 0) "Added ${shows(r.feedsAdded)}" else null,
            if (updated.isNotEmpty()) "Updated $updated" else null,
        ).joinToString(" · ").ifEmpty {
            if (r.totalFeedsInFile > 0) "Nothing new in that file" else "No shows in that file"
        }
    }

    /**
     * Quiet sync status for App Settings: derives strictly from [LayerSyncState.mode] so standalone
     * phones read calmly ("Saved on this phone") and one-tap actions appear only when useful (UX Manifesto §6, §11).
     */
    fun layerSyncStatus(sync: LayerSyncState, now: Long, zone: ZoneId = ZoneId.systemDefault()): LayerSyncStatusUi {
        val lastSynced = if (sync.lastOkAt > 0L) {
            ago(sync.lastOkAt, now, zone).let {
                if (it == "now") "just now"
                else if (now - sync.lastOkAt < 7 * DAY) "$it ago"
                else it
            }
        } else null
        return when (sync.mode) {
            LayerSyncMode.STANDALONE -> LayerSyncStatusUi(
                title = "Saved on this phone",
                detail = "Shows, progress and downloads",
            )
            LayerSyncMode.OFFERED -> LayerSyncStatusUi(
                title = "Layer sync",
                detail = "Sync shows and progress across devices",
                action = "Connect",
            )
            LayerSyncMode.CONNECTED -> when {
                sync.error != null -> LayerSyncStatusUi(
                    title = "Layer sync problem",
                    detail = fetchError(sync.error),
                    action = "Retry",
                    isError = true,
                )
                sync.stale -> LayerSyncStatusUi(
                    title = "Layer sync offline",
                    detail = if (lastSynced != null) "Last synced $lastSynced" else "Not synced yet",
                    action = "Retry",
                )
                else -> LayerSyncStatusUi(
                    title = "Layer sync",
                    detail = if (lastSynced != null) "Last synced $lastSynced" else "Connected",
                )
            }
        }
    }
}
